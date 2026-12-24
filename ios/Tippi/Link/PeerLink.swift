/// The encrypted link to one other device: agrees keys, renews them, and carries messages.
///
/// Everything here happens at once, with nothing awaited halfway, so no message can arrive between two
/// steps that belong together.
@MainActor
final class PeerLink {
  struct Handlers {
    /// The secret shared with this peer for this purpose, or nil if there is none.
    let secret: @MainActor (Purpose) -> Bytes?
    /// Hands an envelope to the relay, and says later whether the relay passed it on.
    let transmit: @MainActor (Envelope, @escaping Pending<Void>.Completion) -> Void
    /// Saves a new pairing before it is used. If that fails, the pairing does too.
    let paired: @MainActor (_ pairSecret: Bytes) throws -> Void
    /// Handles a message. The peer is told it arrived only once `done` is called.
    let received: @MainActor (_ message: Bytes, _ done: @escaping @MainActor () -> Void) -> Void
  }

  private static let handshakeLimit = Duration.seconds(15)
  private static let receiptLimit = Duration.seconds(30)
  /// How long the last session stays open after new keys, for messages already on their way.
  private static let previousLimit = Duration.seconds(60)

  /// A handshake this phone wants, and everyone waiting for it.
  private final class Connecting {
    let purpose: Purpose
    var initiator: Initiator?
    /// The peer is starting one too, and theirs is the one that counts.
    var hasYielded = false
    var waiting: [Pending<Void>.Completion] = []
    var timer: Pending<Void>?

    init(_ purpose: Purpose) { self.purpose = purpose }
  }

  private let identity: Identity
  private let peer: DeviceID
  private let handlers: Handlers
  private var current: Session?
  private var previous: Session?
  private var previousTimer: Pending<Void>?
  private var responder: Responder?
  private var connecting: Connecting?
  private var receipts: [Bytes: (session: Session, pending: Pending<Void>)] = [:]

  init(_ identity: Identity, to peer: DeviceID, _ handlers: Handlers) {
    self.identity = identity
    self.peer = peer
    self.handlers = handlers
  }

  /// Sends one message. It completes once the other device has decrypted and handled it.
  func send(_ message: Bytes, _ completion: @escaping Pending<Void>.Completion) {
    guard message.count <= Record.maxContent else { return completion(.failure(.tooLarge)) }
    if let current, !current.isWornOut(now: .now) {
      return send(message, in: current, completion)
    }
    connect(.session) { [weak self] result in
      if case .failure(let error) = result { return completion(.failure(error)) }
      guard let self, let current else { return completion(.failure(.sessionLost)) }
      send(message, in: current, completion)
    }
  }

  /// Agrees new keys with the peer. Calls made while that is under way share its result.
  func connect(_ purpose: Purpose, _ completion: @escaping Pending<Void>.Completion) {
    // Pairing leaves a session behind too, so it also serves anyone who only wants a session.
    if let connecting, connecting.purpose == .pairing || purpose == .session {
      connecting.waiting.append(completion)
      return
    }
    let new = Connecting(purpose)
    new.waiting = (connecting?.waiting ?? []) + [completion]
    connecting?.waiting = []
    connecting = new
    new.timer = Pending { [weak self, weak new] result in
      if let self, let new, case .failure = result { end(new, result) }
    }
    new.timer?.expire(after: Self.handshakeLimit)

    guard let secret = handlers.secret(purpose),
      let initiator = Initiator(context(purpose, secret))
    else { return end(new, .failure(.notPaired)) }
    new.initiator = initiator
    handlers.transmit(initiator.hello) { [weak self, weak new] result in
      if let self, let new, case .failure = result { end(new, result) }
    }
  }

  /// Takes an envelope the relay says came from this peer. Anything that doesn't check out is dropped.
  func receive(_ envelope: Envelope) {
    switch envelope.kind {
    case .hello: onHello(envelope)
    case .reply: onReply(envelope)
    case .finish: onFinish(envelope)
    case .welcome: onWelcome(envelope)
    case .record: onRecord(envelope)
    case .reset: onReset(envelope.sessionID)
    case .codeStart, .codeAnswer: break
    }
  }

  /// Ends the link and gives up on everything still waiting.
  func dispose(_ error: LinkError) {
    current = nil
    previous = nil
    responder = nil
    if let connecting { end(connecting, .failure(error)) }
    for receipt in receipts.values { receipt.pending.end(.failure(error)) }
  }

  // MARK: Handshake

  private func onHello(_ hello: Envelope) {
    // Only the device that scanned or typed a code starts a pairing, and that is always this phone.
    guard Purpose(hello: hello) == .session, !prefersOwn,
      let secret = handlers.secret(.session),
      let responder = Responder(context(.session, secret), hello: hello)
    else { return }
    connecting?.hasYielded = true
    connecting?.initiator = nil
    self.responder = responder
    handlers.transmit(responder.reply) { _ in }
  }

  /// Settles which handshake counts when both devices start one. Both must reach the same answer:
  /// pairing beats a session, and otherwise the lower ID's counts.
  private var prefersOwn: Bool {
    guard let connecting, !connecting.hasYielded else { return false }
    return connecting.initiator?.established != nil || connecting.purpose == .pairing
      || identity.deviceID.text < peer.text
  }

  private func onReply(_ reply: Envelope) {
    guard let connecting, connecting.initiator?.sessionID == reply.sessionID,
      let finish = try? connecting.initiator?.finish(reply)
    else { return }
    handlers.transmit(finish) { [weak self] result in
      if case .failure = result { self?.end(connecting, result) }
    }
  }

  private func onFinish(_ finish: Envelope) {
    guard let responder, responder.reply.sessionID == finish.sessionID,
      let (established, welcome) = try? responder.complete(finish)
    else { return }
    self.responder = nil
    // Sent before anything can use the session, or a record could overtake it.
    handlers.transmit(welcome) { _ in }
    adopt(established.session, for: .session)
  }

  private func onWelcome(_ welcome: Envelope) {
    guard let connecting, let initiator = connecting.initiator,
      initiator.sessionID == welcome.sessionID, let established = initiator.complete(welcome)
    else { return }
    if connecting.purpose == .pairing {
      do {
        try handlers.paired(established.pairSecret)
      } catch {
        return end(connecting, .failure(.storageFailed))
      }
    }
    adopt(established.session, for: connecting.purpose)
  }

  private func adopt(_ session: Session, for purpose: Purpose) {
    previous = current
    current = session
    previousTimer?.end(.failure(.closed))
    previousTimer = Pending { [weak self] result in
      if case .failure(.timeout) = result { self?.previous = nil }
    }
    previousTimer?.expire(after: Self.previousLimit)
    // A plain session isn't what someone waiting to pair asked for.
    if let connecting, purpose == .pairing || connecting.purpose == .session {
      end(connecting, .success(()))
    }
  }

  private func end(_ ended: Connecting, _ result: Result<Void, LinkError>) {
    // Emptied first, because whoever hears of it may start something new here.
    if connecting === ended { connecting = nil }
    let waiting = ended.waiting
    ended.waiting = []
    ended.timer?.end(.success(()))
    for completion in waiting { completion(result) }
  }

  private func context(_ purpose: Purpose, _ secret: Bytes) -> HandshakeContext {
    HandshakeContext(identity: identity, peer: peer, purpose: purpose, sharedSecret: secret)
  }

  // MARK: Records

  private func send(
    _ message: Bytes, in session: Session, _ completion: @escaping Pending<Void>.Completion
  ) {
    let id = Primitives.random(16)
    let pending = Pending<Void> { [weak self] result in
      self?.receipts[id] = nil
      completion(result)
    }
    receipts[id] = (session, pending)
    send(Record(.message, messageID: id, content: message), in: session) { result in
      switch result {
      case .success: pending.expire(after: Self.receiptLimit)
      case .failure: pending.end(result)
      }
    }
  }

  private func send(
    _ record: Record, in session: Session, _ completion: @escaping Pending<Void>.Completion
  ) {
    guard let envelope = try? session.seal(.record, record.bytes) else {
      return completion(.failure(.sessionLost))
    }
    handlers.transmit(envelope, completion)
  }

  private func onRecord(_ envelope: Envelope) {
    guard let session = session(envelope.sessionID) else {
      // This phone may have restarted. The peer should agree new keys instead of waiting.
      return handlers.transmit(Envelope(.reset, sessionID: envelope.sessionID)) { _ in }
    }
    guard let record = session.open(envelope).flatMap(Record.init) else { return }
    switch record.type {
    case .receipt:
      receipts[record.messageID]?.pending.end(.success(()))
    case .message:
      handlers.received(record.content) { [weak self] in
        self?.send(Record(.receipt, messageID: record.messageID), in: session) { _ in }
      }
    }
  }

  /// The peer no longer has a session. A forged reset can only cost a new handshake.
  private func onReset(_ sessionID: Bytes) {
    guard let lost = session(sessionID) else { return }
    if lost === current { current = nil } else { previous = nil }
    for receipt in receipts.values where receipt.session === lost {
      receipt.pending.end(.failure(.sessionLost))
    }
  }

  private func session(_ id: Bytes) -> Session? {
    [current, previous].compactMap { $0 }.first { $0.id == id }
  }
}

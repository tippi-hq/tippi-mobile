/// Where the secrets shared with paired devices are kept.
@MainActor
protocol PeerSecrets: AnyObject {
  func secret(for peer: DeviceID) -> Bytes?
  func save(_ secret: Bytes, for peer: DeviceID, through relay: RelayAddress) throws
  func delete(_ peer: DeviceID) throws
}

/// This phone's connection, through one relay, to all the devices it is paired with there.
@MainActor
final class DeviceLink {
  struct Handlers {
    /// Handles a message. The same one can come twice if the sender never heard that it arrived.
    let onMessage:
      @MainActor (_ from: DeviceID, _ message: Bytes, _ done: @escaping @MainActor () -> Void) ->
        Void
    let onUnpaired: @MainActor (DeviceID) -> Void
    let onClosed: @MainActor () -> Void
  }

  /// Typed codes that led to a device. They are used up, so a relay that finds one again is lying to get
  /// another guess. Kept outside the connection, because the relay can end that whenever it likes.
  private static var triedCodes: Set<String> = []
  private static let answerLimit = Duration.seconds(15)

  private let identity: Identity
  let relay: RelayAddress
  private let secrets: any PeerSecrets
  private let handlers: Handlers
  private var connection: RelayConnection?
  private var links: [DeviceID: PeerLink] = [:]
  /// Secrets for the pairings under way right now.
  private var pairing: [DeviceID: Bytes] = [:]
  private var isPairing = false
  private var exchanges: [DeviceID: (exchange: CodeExchange, answer: Pending<Envelope>)] = [:]

  private init(
    _ identity: Identity, _ relay: RelayAddress, _ secrets: any PeerSecrets, _ handlers: Handlers
  ) {
    self.identity = identity
    self.relay = relay
    self.secrets = secrets
    self.handlers = handlers
  }

  /// Connects to the relay and signs in.
  static func connect(
    to relay: RelayAddress, as identity: Identity, secrets: any PeerSecrets, handlers: Handlers,
    over socket: (any Socket)? = nil
  ) async throws -> DeviceLink {
    let link = DeviceLink(identity, relay, secrets, handlers)
    link.connection = try await RelayConnection.open(
      relay, as: identity, over: socket ?? SystemSocket(relay, deviceID: identity.deviceID),
      handlers: .init(
        onEvent: { [weak link] in link?.on($0) },
        onClosed: { [weak link] in link?.onConnectionClosed() }))
    return link
  }

  /// Pairs with the device showing this code. Returns that device's ID. If pairing starts and then
  /// fails, neither device stays paired, even if they were before.
  func pair(with code: PairingCode) async throws -> DeviceID {
    // One at a time, or two with the same device would end each other's.
    guard !isPairing else { throw LinkError.busy }
    isPairing = true
    defer { isPairing = false }
    let peer =
      switch code {
      case .scanned(let code): try await join(code)
      case .typed(let code): try await find(code)
      }
    do {
      if case .typed(let code) = code { pairing[peer] = try await agree(on: code, with: peer) }
      try await result { link(to: peer).connect(.pairing, $0) }
      pairing[peer] = nil
      // Until the relay hears this, the pairing ends by itself after five minutes.
      _ = try await request(.confirm(peer))
      // It may have been unpaired again already.
      guard secrets.secret(for: peer) != nil else { throw LinkError.notPaired }
    } catch {
      // The other device may think it worked. Ending it on both never leaves half a pairing.
      try? await unpair(peer)
      throw error
    }
    return peer
  }

  /// Sends an encrypted message. Returns once the other device has handled it.
  func send(_ message: Bytes, to peer: DeviceID) async throws {
    try await result { link(to: peer).send(message, $0) }
  }

  /// Ends a pairing, on both devices.
  func unpair(_ peer: DeviceID) async throws {
    // Forgotten here first, so the pairing is over even if the relay can't be reached.
    let forgotten = Result { try forget(peer) }
    _ = try await request(.unpair(peer))
    try forgotten.get()
  }

  var isOpen: Bool { connection?.isClosed == false }

  func close() { connection?.close() }

  // MARK: Pairing

  private func join(_ code: ScannedCode) async throws -> DeviceID {
    guard RelayAddress(code.relay) == relay else { throw LinkError.differentRelay }
    do {
      _ = try await request(.join(host: code.host, invite: code.invite))
    } catch let error where error as? LinkError == .closed || error as? LinkError == .timeout {
      // It may have worked all the same, so this ends like any pairing that fails.
      try? await unpair(code.host)
      throw error
    }
    pairing[code.host] = code.secret
    return code.host
  }

  private func find(_ code: TypedCode) async throws -> DeviceID {
    let written = code.name + code.secret
    guard !Self.triedCodes.contains(written) else { throw LinkError.codeUnknown }
    guard let peer = try await request(.find(invite: code.invite)) else {
      throw LinkError.codeUnknown
    }
    // Asked again, because the same code may have been typed twice in the meantime.
    guard Self.triedCodes.insert(written).inserted else { throw LinkError.codeUnknown }
    return peer
  }

  /// Turns the typed code into a secret with the device that shows it.
  private func agree(on code: TypedCode, with peer: DeviceID) async throws -> Bytes {
    guard let exchange = CodeExchange(code, typing: identity.deviceID, showing: peer) else {
      throw LinkError.codeWrong
    }
    defer { exchanges[peer] = nil }
    let answer: Envelope = try await result { completion in
      let answer = Pending(completion)
      answer.expire(after: Self.answerLimit)
      exchanges[peer] = (exchange, answer)
      transmit(exchange.start, to: peer) {
        if case .failure(let error) = $0 { answer.end(.failure(error)) }
      }
    }
    guard let secret = exchange.finish(answer) else { throw LinkError.codeWrong }
    return secret
  }

  // MARK: The relay

  private func on(_ event: RelayConnection.Event) {
    switch event {
    case .unpaired(let peer):
      // If the secret can't be deleted it is useless anyway: the relay carries nothing for it any more.
      try? forget(peer)
      handlers.onUnpaired(peer)
    case .message(let peer, let payload):
      guard let envelope = Envelope(payload) else { return }
      if envelope.kind == .codeAnswer {
        guard let (exchange, answer) = exchanges[peer], exchange.sessionID == envelope.sessionID
        else { return }
        answer.end(.success(envelope))
      } else if links[peer] != nil || secrets.secret(for: peer) != nil {
        link(to: peer).receive(envelope)
      }
    }
  }

  private func link(to peer: DeviceID) -> PeerLink {
    if let link = links[peer] { return link }
    let link = PeerLink(
      identity, to: peer,
      .init(
        secret: { [weak self] purpose in
          purpose == .pairing ? self?.pairing[peer] : self?.secrets.secret(for: peer)
        },
        transmit: { [weak self] envelope, completion in
          guard let self else { return completion(.failure(.closed)) }
          transmit(envelope, to: peer, completion)
        },
        paired: { [relay, secrets] in try secrets.save($0, for: peer, through: relay) },
        received: { [weak self] in self?.handlers.onMessage(peer, $0, $1) }))
    links[peer] = link
    return link
  }

  private func transmit(
    _ envelope: Envelope, to peer: DeviceID, _ completion: @escaping Pending<Void>.Completion
  ) {
    guard let connection else { return completion(.failure(.closed)) }
    connection.request(.send(to: peer, envelope)) { completion($0.map { _ in }) }
  }

  private func request(_ request: RelayFrame.Request) async throws -> DeviceID? {
    guard let connection else { throw LinkError.closed }
    return try await result { connection.request(request, $0) }
  }

  private func forget(_ peer: DeviceID) throws {
    pairing[peer] = nil
    exchanges[peer]?.answer.end(.failure(.notPaired))
    links.removeValue(forKey: peer)?.dispose(.notPaired)
    try secrets.delete(peer)
  }

  private func onConnectionClosed() {
    for link in links.values { link.dispose(.closed) }
    links = [:]
    for (_, answer) in exchanges.values { answer.end(.failure(.closed)) }
    handlers.onClosed()
  }
}

import Testing

@testable import Tippi

/// Two devices joined by a relay that an attacker controls.
@MainActor
private final class LinkedPair {
  @MainActor
  final class Side {
    let identity = Identity()!  // A fresh random seed always makes a key pair.
    var secret: Bytes
    var link: PeerLink!
    var received: [String] = []
    init(secret: Bytes) { self.secret = secret }
  }

  let a: Side
  let b: Side
  /// What the relay does with each envelope from one side: pass on, change, repeat or drop.
  var interfere: (_ envelope: Envelope, _ fromA: Bool) -> [Envelope] = { envelope, _ in [envelope] }

  init() {
    let secret = Primitives.random(32)
    a = Side(secret: secret)
    b = Side(secret: secret)
    restart(a)
    restart(b)
  }

  /// Gives a device a new link, as if its app had started again.
  func restart(_ side: Side) {
    let other = side === a ? b : a
    side.link = PeerLink(
      side.identity, to: other.identity.deviceID,
      .init(
        secret: { _ in side.secret },
        transmit: { [weak self] envelope, completion in
          // The devices may still have something to say once the test is over.
          guard let self else { return completion(.failure(.closed)) }
          let passedOn = interfere(envelope, side === a)
          // Later, as over a real network.
          Task {
            for envelope in passedOn { other.link.receive(envelope) }
            completion(.success(()))
          }
        },
        paired: { side.secret = $0 },
        received: { message, done in
          side.received.append(String(decoding: message, as: UTF8.self))
          done()
        }))
  }

  func send(_ text: String, from side: Side) async throws {
    try await result { side.link.send(Bytes(text.utf8), $0) }
  }
}

@MainActor
private func settle() async { try? await Task.sleep(for: .milliseconds(50)) }

private func changed(_ envelope: Envelope) -> Envelope {
  var body = envelope.body
  body[body.count - 1] ^= 1
  return Envelope(envelope.kind, sessionID: envelope.sessionID, body: body)
}

@MainActor
@Suite(.timeLimit(.minutes(1))) struct PeerLinkTests {
  private let pair = LinkedPair()

  @Test func messagesGoBothWays() async throws {
    try await pair.send("hello", from: pair.a)
    try await pair.send("hi", from: pair.b)
    #expect(pair.b.received == ["hello"])
    #expect(pair.a.received == ["hi"])
  }

  @Test func messagesSentAtOnceArriveInOrder() async throws {
    let sent = (0..<50).map(String.init)
    var arrived = 0
    for text in sent {
      pair.a.link.send(Bytes(text.utf8)) { if case .success = $0 { arrived += 1 } }
    }
    try await pair.send("last", from: pair.a)
    #expect(pair.b.received == sent + ["last"])
    #expect(arrived == 50)
  }

  @Test func bothDevicesCanStartAtOnce() async throws {
    for _ in 0..<50 {
      let pair = LinkedPair()
      async let one: Void = pair.send("from a", from: pair.a)
      async let other: Void = pair.send("from b", from: pair.b)
      _ = try await (one, other)
      #expect(pair.a.received == ["from b"])
      #expect(pair.b.received == ["from a"])
    }
  }

  @Test func messagesHaveALimit() async throws {
    let largest = String(repeating: "x", count: Record.maxContent)
    try await pair.send(largest, from: pair.a)
    #expect(pair.b.received == [largest])
    await #expect(throws: LinkError.tooLarge) { try await pair.send(largest + "x", from: pair.a) }
  }

  @Test func messagesGetThroughAfterTheOtherRestarts() async throws {
    try await pair.send("before", from: pair.a)
    pair.restart(pair.b)
    await #expect(throws: LinkError.sessionLost) { try await pair.send("lost", from: pair.a) }
    try await pair.send("after", from: pair.a)
    #expect(pair.b.received == ["before", "after"])
  }

  @Test func messagesFailWhenTheRelayCannotPassThemOn() async {
    pair.a.link = PeerLink(
      pair.a.identity, to: pair.b.identity.deviceID,
      .init(
        secret: { [pair] _ in pair.a.secret }, transmit: { $1(.failure(.offline)) },
        paired: { _ in }, received: { _, _ in }))
    await #expect(throws: LinkError.offline) { try await pair.send("hello", from: pair.a) }
  }

  @Test func theSenderHearsOnlyOnceTheAppHasTheMessage() async throws {
    var finish: (@MainActor () -> Void)?
    pair.b.link = PeerLink(
      pair.b.identity, to: pair.a.identity.deviceID,
      .init(
        secret: { [pair] _ in pair.b.secret },
        transmit: { [pair] envelope, _ in Task { pair.a.link.receive(envelope) } },
        paired: { _ in }, received: { finish = $1 }))
    var heard = false
    pair.a.link.send([1]) { _ in heard = true }
    while finish == nil { await Task.yield() }
    await settle()
    #expect(!heard)
    let done = try #require(finish)
    done()
    while !heard { await Task.yield() }
  }

  @Test func aNewSessionIsAgreedAfterAnHour() throws {
    let key = Primitives.derive("test", from: [1])
    let start = ContinuousClock.now
    let session = Session(id: Bytes(repeating: 0, count: 16), sending: key, receiving: key, now: start)
    #expect(!session.isWornOut(now: start + .seconds(3599)))
    #expect(session.isWornOut(now: start + .seconds(3600)))
  }

  @Test func disposingEndsEverythingThatWaits() async {
    pair.interfere = { _, _ in [] }
    var failures: [LinkError] = []
    for _ in 0..<2 {
      pair.a.link.send([1]) { if case .failure(let error) = $0 { failures.append(error) } }
    }
    pair.a.link.dispose(.notPaired)
    #expect(failures == [.notPaired, .notPaired])
  }

  // MARK: An attacker who controls the relay

  @Test func theRelayCannotReplayMessages() async throws {
    pair.interfere = { envelope, _ in envelope.kind == .record ? [envelope, envelope] : [envelope] }
    try await pair.send("pay once", from: pair.a)
    await settle()
    #expect(pair.b.received == ["pay once"])
  }

  @Test func theRelayCannotReplayAWholeConversation() async throws {
    var recorded: [Envelope] = []
    pair.interfere = { envelope, fromA in
      if fromA { recorded.append(envelope) }
      return [envelope]
    }
    try await pair.send("pay once", from: pair.a)
    pair.restart(pair.b)
    for envelope in recorded { pair.b.link.receive(envelope) }
    await settle()
    #expect(pair.b.received == ["pay once"])
  }

  @Test(arguments: [Envelope.Kind.hello, .reply, .finish, .welcome, .record])
  func theRelayCannotChangeAnything(kind: Envelope.Kind) async {
    var hasChanged = false
    pair.interfere = { envelope, _ in
      guard envelope.kind == kind else { return [envelope] }
      hasChanged = true
      return [changed(envelope)]
    }
    var succeeded = false
    pair.a.link.send([1]) { if case .success = $0 { succeeded = true } }
    while !hasChanged { await Task.yield() }
    await settle()
    #expect(!succeeded)
    #expect(pair.b.received.isEmpty)
  }

  @Test func theWrongSecretDoesNotConnect() async {
    pair.a.secret = Primitives.random(32)
    var hasAnswered = false
    pair.interfere = { envelope, fromA in
      if !fromA { hasAnswered = true }
      return [envelope]
    }
    var succeeded = false
    pair.a.link.connect(.session) { if case .success = $0 { succeeded = true } }
    while !hasAnswered { await Task.yield() }
    await settle()
    #expect(!succeeded)
  }

  @Test func nobodyCanStartAPairingWithThisPhone() async {
    var replies = 0
    pair.interfere = { envelope, fromA in
      if !fromA { replies += 1 }
      return [envelope]
    }
    pair.a.link.connect(.pairing) { _ in }
    await settle()
    #expect(replies == 0)
  }
}

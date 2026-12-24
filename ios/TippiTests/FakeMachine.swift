import Foundation

@testable import Tippi

/// A machine that shows a code and really pairs, with the relay's part of it included.
@MainActor
final class FakeMachine {
  let identity = Identity()!  // A fresh random seed always makes a key pair.
  private(set) var isPaired = false
  /// Messages it has decrypted.
  private(set) var received: [Message?] = []
  /// What it says back to a message, once that has arrived.
  var reply: (Message) -> [Message] = { _ in [] }
  /// The secret for connecting again, once paired.
  private(set) var pairSecret: Bytes?
  /// Never the same one twice, because the app remembers the codes it has tried.
  let typedCode = String((0..<10).map { _ in "ABCDEFGHIJKLMNOPQRSTUVWXYZ".randomElement()! })
  /// Shared through the code. A typed one takes an exchange first.
  private var codeSecret = Primitives.random(32)
  private var responder: Responder?
  private var session: Session?

  var id: DeviceID { identity.deviceID }

  func code(relay: String = "relay.example.com") -> ScannedCode? {
    ScannedCode(
      "tippi://pair?v=1&relay=wss%3A%2F%2F\(relay)&host=\(id.text)&secret=\(codeSecret.base64URL)")
  }

  /// Answers a frame that the phone sent to the relay.
  func answer(_ frame: RelayFrame, over relay: FakeRelay, to phone: DeviceID) {
    switch frame.type {
    case "join":
      isPaired = true
    case "find":
      isPaired = true
      return relay.reply("found", to: frame) { $0.host = id.text }
    case "unpair" where frame.peer == id.text:
      isPaired = false
    case "send":
      guard isPaired, frame.to == id.text,
        let envelope = frame.payload.flatMap(Bytes.init(base64URL:)).flatMap(Envelope.init)
      else { return relay.reply("error", to: frame) { $0.code = "not_paired" } }
      relay.reply("ok", to: frame)
      let count = received.count
      if let answer = answer(envelope, from: phone) { relay.pass(answer, from: id) }
      if received.count > count, let message = received.last ?? nil {
        for reply in reply(message) { say(reply, over: relay) }
      }
      return
    default:
      break
    }
    relay.reply("ok", to: frame)
  }

  func say(_ message: Message, over relay: FakeRelay) {
    guard let content = try? message.encoded(),
      let envelope = try? session?.seal(
        .record, Record(.message, messageID: Primitives.random(16), content: content).bytes)
    else { return }
    relay.pass(envelope, from: id)
  }

  private func answer(_ envelope: Envelope, from phone: DeviceID) -> Envelope? {
    switch envelope.kind {
    case .codeStart:
      return answer(codeStart: envelope, from: phone)
    case .hello:
      guard let purpose = Purpose(hello: envelope),
        let secret = purpose == .pairing ? codeSecret : pairSecret
      else { return nil }
      responder = Responder(
        .init(identity: identity, peer: phone, purpose: purpose, sharedSecret: secret),
        hello: envelope)
      return responder?.reply
    case .finish:
      guard let (established, welcome) = try? responder?.complete(envelope) else { return nil }
      session = established.session
      if responder?.context.purpose == .pairing { pairSecret = established.pairSecret }
      return welcome
    case .record:
      guard let record = session?.open(envelope).flatMap(Record.init), record.type == .message
      else { return nil }
      received.append(Message(record.content))
      return try? session?.seal(.record, Record(.receipt, messageID: record.messageID).bytes)
    default:
      return nil
    }
  }

  /// The other half of the app's `CodeExchange`.
  private func answer(codeStart start: Envelope, from phone: DeviceID) -> Envelope? {
    var scalar = Primitives.random(32)
    scalar[31] &= 0x0f
    guard let code = TypedCode(typedCode),
      let own = CodeExchange(
        code, typing: phone, showing: id, sessionID: start.sessionID, random: scalar)?.start.body,
      let point = Primitives.multiply(start.body, by: scalar)
    else { return nil }
    let key = Primitives.sha512(
      CodeExchange.withLengths(Bytes("CPaceRistretto255_ISK".utf8), start.sessionID, point)
        + CodeExchange.withLengths(start.body, [], own, []))
    codeSecret = Primitives.derive("tippi v2 code secret", from: key).bytes
    let check = Primitives.derive("tippi v2 code check", from: key).bytes
    return Envelope(.codeAnswer, sessionID: start.sessionID, body: own + check)
  }
}

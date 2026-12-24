@testable import Tippi

/// A relay that signs any device in, then answers each request however the test likes.
@MainActor
final class FakeRelay: Socket {
  typealias Answer = (_ frame: RelayFrame, _ relay: FakeRelay) -> Void

  static let stranger = Identity()!.deviceID  // A fresh random seed always makes a key pair.
  private(set) var frames: [RelayFrame] = []
  private let answer: Answer
  private var waiting: [String] = []
  private var reader: CheckedContinuation<String, any Error>?
  private(set) var isClosed = false
  private(set) var hasSignedIn = false

  /// One that `isSilent` lets nobody in until it is told to.
  init(isSilent: Bool = false, _ answer: @escaping Answer) {
    self.answer = answer
    if !isSilent { letIn() }
  }

  func letIn() {
    var challenge = RelayFrame(type: "challenge")
    challenge.nonce = Bytes(repeating: 1, count: 32).base64URL
    tell(challenge)
  }

  func tell(_ frame: RelayFrame) {
    if let text = try? frame.encoded() { tell(text) }
  }

  func tell(_ text: String) {
    guard let reader else { return waiting.append(text) }
    self.reader = nil
    reader.resume(returning: text)
  }

  func reply(_ type: String, to frame: RelayFrame, _ change: (inout RelayFrame) -> Void = { _ in }) {
    var reply = RelayFrame(type: type)
    reply.id = frame.id
    change(&reply)
    tell(reply)
  }

  /// Hands the phone something another device sent.
  func pass(_ envelope: Envelope, from peer: DeviceID) {
    var message = RelayFrame(type: "message")
    message.from = peer.text
    message.payload = envelope.bytes.base64URL
    tell(message)
  }

  func count(_ type: String) -> Int { frames.count { $0.type == type } }

  func send(_ text: String) {
    guard let frame = RelayFrame(text) else { return }
    if frame.type == "auth" {
      hasSignedIn = true
      return tell(RelayFrame(type: "ready"))
    }
    frames.append(frame)
    answer(frame, self)
  }

  func receive() async throws -> String {
    if !waiting.isEmpty { return waiting.removeFirst() }
    if isClosed { throw LinkError.closed }
    return try await withCheckedThrowingContinuation { reader = $0 }
  }

  func close() {
    isClosed = true
    reader?.resume(throwing: LinkError.closed)
    reader = nil
  }
}

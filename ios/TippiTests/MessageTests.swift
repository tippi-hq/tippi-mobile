import Foundation
import Testing

@testable import Tippi

@Suite struct MessageTests {
  private func name(_ json: String) -> Message? { Message(Bytes(json.utf8)) }

  @Test func namesArrive() throws {
    #expect(try Message(Message.name("Naveen's Mac").encoded()) == .name("Naveen's Mac"))
  }

  @Test func namesCannotUpsetTheScreen() {
    #expect(name(#"{"type":"name","name":" a\n\u202eb\u0000 "}"#) == .name("ab"))
    let long = String(repeating: "x", count: 5000)
    #expect(name(#"{"type":"name","name":"\#(long)"}"#) == .name(String(long.prefix(64))))
    // One letter, as far as Swift is concerned.
    let tall = "a" + String(repeating: "\u{301}", count: 5000)
    #expect(name(#"{"type":"name","name":"\#(tall)"}"#) == .name("a" + String(repeating: "\u{301}", count: 63)))
  }

  @Test(arguments: [
    "", "[]", #"{"type":"name"}"#, #"{"type":"name","name":" "}"#, #"{"type":"name","name":5}"#,
    #"{"type":"new","name":"x"}"#,
  ])
  func anythingElseIsNoMessage(json: String) { #expect(name(json) == nil) }

  private static let part = Message.Part(content: Bytes("hello".utf8), more: true)

  @Test(arguments: [
    Message.request(id: "a", method: "POST", path: "/v1/x?y", headers: ["range": "z"], part),
    .request(id: "a", method: "GET", path: "/", headers: [:], .init()),
    .response(id: "a", status: 200, headers: ["etag": "1"], part),
    .part(id: "a", number: 3, part), .part(id: "a", number: 1, .init()), .cancel(id: "a"),
  ])
  func requestsArriveAsTheyWereSent(message: Message) throws {
    #expect(try Message(message.encoded()) == message)
  }

  /// As Node's `deflateRawSync("hello")` packs it.
  @Test func contentIsRawDeflate() {
    #expect(
      name(#"{"type":"part","id":"a","n":1,"body":"y0jNyckHAA==","more":true}"#)
        == .part(id: "a", number: 1, Self.part))
  }

  @Test(arguments: ["!", "AAAA", ""])
  func contentThatCannotBeReadEndsTheRequest(body: String) {
    #expect(
      name(#"{"type":"part","id":"a","n":1,"body":"\#(body)","more":true}"#) == .cancel(id: "a"))
  }

  @Test func contentThatWasCutOffIsNotTakenForTheWhole() throws {
    let packed = try Deflate.pack(Bytes((0..<20_000).map { UInt8($0 % 251) }))
    for length in [1, packed.count / 2, packed.count - 1] {
      #expect(Deflate.unpack(packed.prefix(length), atMost: 20_000) == nil)
    }
  }

  @Test func aSmallMessageCannotFillTheMemory() throws {
    let allowed = Bytes(repeating: 0, count: 1024 * 1024)
    let fits = Message.part(id: "a", number: 1, .init(content: allowed))
    #expect(try Message(fits.encoded()) == fits)
    let bomb = Message.part(id: "a", number: 1, .init(content: allowed + [0]))
    #expect(try Message(bomb.encoded()) == .cancel(id: "a"))
  }

  @Test(arguments: [
    #"{"type":"part","id":"a"}"#, #"{"type":"part","n":1}"#, #"{"type":"response","id":"a"}"#,
    #"{"type":"request","id":"a","method":"GET"}"#, #"{"type":"cancel"}"#,
  ])
  func aMessageWithSomethingMissingIsNone(json: String) { #expect(name(json) == nil) }
}

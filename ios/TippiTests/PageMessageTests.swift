import Foundation
import Testing

@testable import Tippi

@Suite struct PageMessageTests {
  private static let id = Bytes(repeating: 1, count: 16).base64URL

  private func message(_ fields: [String: Any]) throws -> PageMessage? {
    var all: [String: Any] = ["type": "request", "id": Self.id, "method": "GET", "path": "/v1/x"]
    all.merge(fields) { $1 }
    return PageMessage(String(decoding: try JSONSerialization.data(withJSONObject: all), as: UTF8.self))
  }

  @Test func aRequestIsReadInFull() throws {
    let read = try message([
      "method": "POST", "path": "/v1/a?b", "body": Data("hi".utf8).base64EncodedString(),
      "headers": ["content-type": "text/plain", "range": "bytes=0-", "x-tippi-phone": "", "cookie": "a"],
    ])
    let headers = ["content-type": "text/plain", "range": "bytes=0-"]
    #expect(
      read
        == .request(
          id: Self.id,
          Request(method: "POST", path: "/v1/a?b", headers: headers, content: Bytes("hi".utf8))))
  }

  @Test func theOthersAreReadToo() throws {
    #expect(PageMessage(#"{"type":"machines"}"#) == .machines)
    #expect(PageMessage(#"{"type":"cancel","id":"a"}"#) == .cancel(id: "a"))
    #expect(
      PageMessage(#"{"type":"notifications","id":"a","ask":"request"}"#)
        == .notifications(id: "a", .request))
    #expect(
      PageMessage(#"{"type":"pick","id":"a","from":"camera","original":true}"#)
        == .pick(id: "a", from: .camera, original: true))
    #expect(
      PageMessage(#"{"type":"pick","id":"a","from":"files"}"#)
        == .pick(id: "a", from: .files, original: false))
    #expect(PageMessage(#"{"type":"shared","id":"a"}"#) == .shared(id: "a"))
    #expect(PageMessage(#"{"type":"taken","shares":["a"]}"#) == .taken(shares: ["a"]))
    #expect(PageMessage(#"{"type":"taken"}"#) == nil)
    #expect(
      PageMessage(#"{"type":"file","id":"a","ask":"save","path":"/v1/projects/x","name":"b"}"#)
        == .file(id: "a", .save, path: "/v1/projects/x", name: "b"))
  }

  @Test(arguments: [
    ["path": "/"], ["path": "/index.html"], ["path": "https://example.com/v1/x"], ["path": "/v1"],
    ["path": "/v1/" + String(repeating: "x", count: 8192)], ["method": "CONNECT"], ["method": "get"],
    ["body": "not base64!"],
  ])
  func aRequestTheAppWillNotCarryIsRefused(fields: [String: String]) throws {
    #expect(try message(fields) == .refused(id: Self.id, status: 400))
  }

  @Test func aRequestCanBeAMegabyteAndNoMore() throws {
    let content = Data(count: 1024 * 1024)
    let largest = try message(["body": content.base64EncodedString()])
    #expect(largest == .request(id: Self.id, Request(path: "/v1/x", content: Bytes(content))))
    let larger = try message(["body": (content + [0]).base64EncodedString()])
    #expect(larger == .refused(id: Self.id, status: 413))
  }

  @Test(arguments: [["id": "short"], ["id": "!"], ["type": "keys"], ["type": ""]])
  func anythingElseIsIgnored(fields: [String: String]) throws {
    #expect(try message(fields) == nil)
  }

  @Test(arguments: [
    "", "null", "[]", #"{"type":"cancel"}"#, #"{"type":"request"}"#,
    #"{"type":"notifications"}"#, #"{"type":"notifications","ask":"request"}"#,
    #"{"type":"notifications","id":"a","ask":"all"}"#, #"{"type":"shared"}"#,
    #"{"type":"pick","id":"a","from":"keychain"}"#, #"{"type":"pick","from":"files"}"#,
    #"{"type":"file","id":"a","ask":"delete","path":"/v1/projects/x","name":"b"}"#,
    #"{"type":"file","id":"a","ask":"open","name":"b"}"#,
  ])
  func whatIsNoMessageIsIgnored(text: String) { #expect(PageMessage(text) == nil) }
}

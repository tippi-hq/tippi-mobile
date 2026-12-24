import Foundation

@testable import Tippi

/// The test vectors that tippi cloud publishes. Both apps have to match them.
struct Vectors: Decodable {
  let initiator, responder: Device
  let relaySignIns: [SignIn]
  let pairingCode: Code
  let handshakes: [Handshake]
  let records: Directions
  let reset: Raw
  let malformedEnvelopes: [Refused]

  struct Device: Decodable {
    let seed, publicKey: Raw
    let deviceId: String
  }
  struct SignIn: Decodable {
    let relayUrl, host: String
    let nonce, signature: Raw
  }
  struct Code: Decodable {
    let link, relayUrl, host, inviteId: String
    let secret: Raw
    let refused: [RefusedLink]
  }
  struct RefusedLink: Decodable { let why, link: String }
  struct Handshake: Decodable {
    let purpose: UInt8
    let sharedSecret, sessionId, kemSeed, encapsulationSeed, pairSecret: Raw
    let hello, reply, finish, welcome: Raw
    let refusedHellos, refusedReplies, refusedFinishes, refusedWelcomes: [Refused]
  }
  struct Directions: Decodable { let fromInitiator, fromResponder: Records }
  struct Records: Decodable {
    let accepted, acceptedAfterRefused: [Record]
    let refused, malformed: [Refused]
  }
  struct Record: Decodable {
    let type: UInt8
    let messageId, content, envelope: Raw
  }
  struct Refused: Decodable {
    let why: String
    let envelope: Raw
  }
}

struct TypedCodeVectors: Decodable {
  let typingDeviceId, showingDeviceId, code, name, secret, inviteId: String
  let sameCode, notCodes: [String]
  let exchange: Exchange

  struct Exchange: Decodable {
    let sessionId, typingScalar, sharedSecret, start, answer: Raw
    let refusedAnswers: [Vectors.Refused]
  }
}

/// Bytes, written as base64url.
struct Raw: Decodable, Equatable {
  let bytes: Bytes

  init(from decoder: any Decoder) throws {
    let text = try decoder.singleValueContainer().decode(String.self)
    guard let bytes = Bytes(base64URL: text) else { throw Missing() }
    self.bytes = bytes
  }
}

struct Missing: Error {}

func load<T: Decodable>(_ type: T.Type, from name: String) throws -> T {
  guard let file = Bundle(for: Marker.self).url(forResource: name, withExtension: "json") else {
    throw Missing()
  }
  return try JSONDecoder().decode(type, from: Data(contentsOf: file))
}

private final class Marker {}

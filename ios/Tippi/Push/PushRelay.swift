import CryptoKit
import DeviceCheck
import Foundation

/// tippi's own relay, as far as waking phones goes. Only it can, whichever relay the phone is paired
/// through. tippi cloud's docs/protocol.md describes it.
struct PushRelay {
  /// Has the phone's system vouch for this app, and for the hash it is given.
  typealias Prove = @Sendable (_ hash: Data) async throws -> Proof
  typealias Post = @Sendable (URLRequest) async throws -> Int

  struct Proof {
    let keyID: String
    let attestation: Data
  }

  private struct Registration: Encodable {
    let platform = "ios"
    let key: String
    let token: String
    let keyId: String
    let proof: String
  }

  private let address: URL
  private let prove: Prove
  private let post: Post

  init(
    at address: URL = Self.address, prove: @escaping Prove = Self.attest,
    post: @escaping Post = Self.send
  ) {
    (self.address, self.prove, self.post) = (address, prove, post)
  }

  /// Lets whoever has this key wake this phone, through Apple.
  func register(_ key: Bytes, token: String) async throws {
    let host = RelayAddress(address)?.host ?? ""
    let covered = Bytes("tippi wake v1\0\(host)\0".utf8) + key + Bytes(token.utf8)
    let proof = try await prove(Data(Primitives.sha256(covered)))
    try await tell(
      "register",
      Registration(
        key: key.base64URL, token: token, keyId: proof.keyID,
        proof: proof.attestation.base64EncodedString()))
  }

  func forget(_ key: Bytes) async throws { try await tell("forget", ["key": key.base64URL]) }

  private func tell(_ what: String, _ content: some Encodable) async throws {
    guard var parts = URLComponents(url: address, resolvingAgainstBaseURL: false) else {
      throw LinkError.refused
    }
    parts.scheme = parts.scheme == "ws" ? "http" : "https"
    parts.path = "/v1/push/\(what)"
    guard let url = parts.url else { throw LinkError.refused }
    var request = URLRequest(url: url)
    request.httpMethod = "POST"
    request.setValue("application/json", forHTTPHeaderField: "content-type")
    request.httpBody = try JSONEncoder().encode(content)
    guard try await post(request) == 204 else { throw LinkError.refused }
  }

  // A constant that is a valid address.
  private static let tippiRelay = URL(string: "wss://relay.tippi.dev")!

  private static var address: URL {
    #if DEBUG
      // For trying it out with a relay on this computer.
      if let other = ProcessInfo.processInfo.environment["TIPPI_PUSH_URL"].flatMap(URL.init) {
        return other
      }
    #endif
    return tippiRelay
  }

  /// A key vouches for one thing only, so each time takes a new one.
  private static let attest: Prove = { hash in
    #if targetEnvironment(simulator)
      // App Attest needs a real iPhone. tippi's relay refuses this.
      return Proof(keyID: "", attestation: Data())
    #else
      let keyID = try await DCAppAttestService.shared.generateKey()
      let attestation = try await DCAppAttestService.shared.attestKey(keyID, clientDataHash: hash)
      return Proof(keyID: keyID, attestation: attestation)
    #endif
  }

  private static let send: Post = { request in
    // Ephemeral, so nothing about it is written to the phone.
    let session = URLSession(configuration: .ephemeral)
    defer { session.finishTasksAndInvalidate() }
    let (_, response) = try await session.data(for: request)
    return (response as? HTTPURLResponse)?.statusCode ?? 0
  }
}

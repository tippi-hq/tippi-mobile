/// This phone's own key pair. The ID is the fingerprint of the public key.
struct Identity: Sendable {
  let seed: Bytes
  let publicKey: Bytes
  let deviceID: DeviceID
  private let secretKey: Bytes

  /// Without a seed it makes a new identity. Returns nil if a saved seed is damaged.
  init?(seed: Bytes = Primitives.random(32)) {
    guard let keys = Primitives.signingKey(seed: seed) else { return nil }
    self.seed = seed
    (publicKey, secretKey) = keys
    deviceID = DeviceID(publicKey: publicKey)
  }

  func sign(_ message: Bytes) -> Bytes {
    Primitives.sign(message, secretKey: secretKey)
  }

  /// Signs in to a relay. The relay's host is part of it, so no other relay can reuse the answer.
  func signIn(host: String, nonce: Bytes) -> Bytes {
    sign(Bytes("tippi-relay auth v1\0\(host)\0".utf8) + deviceID.bytes + nonce)
  }
}

/// Which device something is from or for: the SHA-256 of its public key.
struct DeviceID: Codable, Hashable, Sendable {
  let bytes: Bytes

  init(publicKey: Bytes) {
    bytes = Primitives.sha256(publicKey)
  }

  init?(_ text: String) {
    guard let bytes = Bytes(base64URL: text), bytes.count == 32 else { return nil }
    self.bytes = bytes
  }

  var text: String { bytes.base64URL }
}

import Clibsodium
import CryptoKit
import Foundation

typealias Bytes = [UInt8]

/// The cryptography the protocol is built from, all of it libsodium's or the system's.
enum Primitives {
  static let kemPublicKeyLength = 1216
  static let kemCiphertextLength = 1120
  static let signatureLength = 64
  static let publicKeyLength = 32

  private static let isReady: Void = {
    // Without it libsodium has no source of randomness, so there is no safe way to carry on.
    precondition(sodium_init() >= 0, "libsodium could not start")
  }()

  static func random(_ count: Int) -> Bytes {
    isReady
    var bytes = Bytes(repeating: 0, count: count)
    randombytes_buf(&bytes, count)
    return bytes
  }

  static func sha256(_ bytes: Bytes) -> Bytes { Bytes(SHA256.hash(data: bytes)) }

  static func sha512(_ bytes: Bytes) -> Bytes { Bytes(SHA512.hash(data: bytes)) }

  /// HKDF-SHA-256 with 32 bytes of output. Every label in the protocol ends in a zero byte.
  static func derive(_ label: String, from input: Bytes, salt: Bytes = []) -> SymmetricKey {
    HKDF<SHA256>.deriveKey(
      inputKeyMaterial: SymmetricKey(data: input), salt: salt, info: Bytes("\(label)\0".utf8),
      outputByteCount: 32)
  }

  // MARK: Ed25519

  static func signingKey(seed: Bytes) -> (publicKey: Bytes, secretKey: Bytes)? {
    isReady
    guard seed.count == 32 else { return nil }
    var publicKey = Bytes(repeating: 0, count: publicKeyLength)
    var secretKey = Bytes(repeating: 0, count: 64)
    guard crypto_sign_seed_keypair(&publicKey, &secretKey, seed) == 0 else { return nil }
    return (publicKey, secretKey)
  }

  static func sign(_ message: Bytes, secretKey: Bytes) -> Bytes {
    var signature = Bytes(repeating: 0, count: signatureLength)
    crypto_sign_detached(&signature, nil, message, UInt64(message.count), secretKey)
    return signature
  }

  static func isSignature(_ signature: Bytes, of message: Bytes, by publicKey: Bytes) -> Bool {
    isReady
    guard signature.count == signatureLength, publicKey.count == publicKeyLength else {
      return false
    }
    return crypto_sign_verify_detached(signature, message, UInt64(message.count), publicKey) == 0
  }

  // MARK: X-Wing

  static func kemKeyPair(seed: Bytes) -> (publicKey: Bytes, secretKey: Bytes)? {
    isReady
    guard seed.count == 32 else { return nil }
    var publicKey = Bytes(repeating: 0, count: kemPublicKeyLength)
    var secretKey = Bytes(repeating: 0, count: 32)
    guard crypto_kem_xwing_seed_keypair(&publicKey, &secretKey, seed) == 0 else { return nil }
    return (publicKey, secretKey)
  }

  /// Makes a secret that only the holder of the public key can open. Returns nil if the key is bad.
  static func encapsulate(to publicKey: Bytes, seed: Bytes) -> (ciphertext: Bytes, secret: Bytes)? {
    isReady
    guard publicKey.count == kemPublicKeyLength, seed.count == 64 else { return nil }
    var ciphertext = Bytes(repeating: 0, count: kemCiphertextLength)
    var secret = Bytes(repeating: 0, count: 32)
    guard crypto_kem_xwing_enc_deterministic(&ciphertext, &secret, publicKey, seed) == 0 else {
      return nil
    }
    return (ciphertext, secret)
  }

  static func decapsulate(_ ciphertext: Bytes, secretKey: Bytes) -> Bytes? {
    guard ciphertext.count == kemCiphertextLength else { return nil }
    var secret = Bytes(repeating: 0, count: 32)
    guard crypto_kem_xwing_dec(&secret, ciphertext, secretKey) == 0 else { return nil }
    return secret
  }

  // MARK: ristretto255

  static func point(fromHash hash: Bytes) -> Bytes? {
    guard hash.count == 64 else { return nil }
    var point = Bytes(repeating: 0, count: 32)
    guard crypto_core_ristretto255_from_hash(&point, hash) == 0 else { return nil }
    return point
  }

  /// Returns nil if the point isn't valid, or if the result is the neutral element.
  static func multiply(_ point: Bytes, by scalar: Bytes) -> Bytes? {
    guard point.count == 32, scalar.count == 32 else { return nil }
    var result = Bytes(repeating: 0, count: 32)
    guard crypto_scalarmult_ristretto255(&result, scalar, point) == 0 else { return nil }
    return result
  }
}

extension SymmetricKey {
  var bytes: Bytes { withUnsafeBytes(Bytes.init) }
}

extension Array where Element == UInt8 {
  /// Reads unpadded base64url. Returns nil unless the text is exactly how these bytes are written:
  /// two spellings of one value would let an ID or a code pass as a new one.
  init?(base64URL text: String) {
    let standard = text.replacing("-", with: "+").replacing("_", with: "/")
    let padding = String(repeating: "=", count: (4 - standard.utf8.count % 4) % 4)
    guard let data = Data(base64Encoded: standard + padding) else { return nil }
    self = Bytes(data)
    guard base64URL == text else { return nil }
  }

  var base64URL: String {
    Data(self).base64EncodedString()
      .replacing("+", with: "-").replacing("/", with: "_").replacing("=", with: "")
  }
}

import Compression
import Foundation

/// Raw deflate (RFC 1951), which the link's messages use for content.
enum Deflate {
  static func pack(_ content: Bytes) throws -> Data {
    // Despite its name, this is deflate without zlib's header.
    try (Data(content) as NSData).compressed(using: .zlib) as Data
  }

  /// Returns nil if it is damaged, or unpacks to more than `limit` bytes.
  static func unpack(_ packed: Data, atMost limit: Int) -> Bytes? {
    guard !packed.isEmpty else { return nil }
    // One byte more, to tell content that just fits from content that was cut off.
    let content = Bytes(unsafeUninitializedCapacity: limit + 1) { buffer, count in
      count = packed.withUnsafeBytes { source in
        guard let to = buffer.baseAddress, let from = source.bindMemory(to: UInt8.self).baseAddress
        else { return 0 }
        return compression_decode_buffer(
          to, buffer.count, from, source.count, nil, COMPRESSION_ZLIB)
      }
    }
    return content.isEmpty || content.count > limit ? nil : content
  }
}

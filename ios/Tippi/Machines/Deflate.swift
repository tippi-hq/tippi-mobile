import Compression
import Foundation

/// Raw deflate (RFC 1951), which the link's messages use for content.
enum Deflate {
  static func pack(_ content: Bytes) throws -> Data {
    // Despite its name, this is deflate without zlib's header.
    try (Data(content) as NSData).compressed(using: .zlib) as Data
  }

  /// Returns nil if it is damaged or cut off, or unpacks to more than `limit` bytes.
  static func unpack(_ packed: Data, atMost limit: Int) -> Bytes? {
    guard !packed.isEmpty else { return nil }
    let stream = UnsafeMutablePointer<compression_stream>.allocate(capacity: 1)
    defer { stream.deallocate() }
    guard
      compression_stream_init(stream, COMPRESSION_STREAM_DECODE, COMPRESSION_ZLIB)
        == COMPRESSION_STATUS_OK
    else { return nil }
    defer { compression_stream_destroy(stream) }
    // Decoding a whole buffer at once is simpler, but doesn't tell when its end is missing.
    var status = COMPRESSION_STATUS_ERROR
    // One byte more, because the end is seen only while there is room.
    let content = Bytes(unsafeUninitializedCapacity: limit + 1) { buffer, count in
      packed.withUnsafeBytes { source in
        guard let to = buffer.baseAddress, let from = source.bindMemory(to: UInt8.self).baseAddress
        else { return }
        (stream.pointee.src_ptr, stream.pointee.src_size) = (from, source.count)
        (stream.pointee.dst_ptr, stream.pointee.dst_size) = (to, buffer.count)
        // It may stop early and want to be called again. Without progress, there is nothing left to read.
        var room = 0
        repeat {
          room = stream.pointee.dst_size
          status = compression_stream_process(stream, Int32(COMPRESSION_STREAM_FINALIZE.rawValue))
        } while status == COMPRESSION_STATUS_OK && (1..<room).contains(stream.pointee.dst_size)
        count = buffer.count - stream.pointee.dst_size
      }
    }
    guard status == COMPRESSION_STATUS_END, (1...limit).contains(content.count) else { return nil }
    return content
  }
}

import Foundation
import UniformTypeIdentifiers

/// A copy of a file that this app has to itself, in a folder of its own.
struct LocalFile: Sendable {
  let url: URL
  /// As the user knows it. On disk it may be called something else.
  let name: String
  let type: UTType

  var size: Int { (try? url.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0 }

  init(url: URL, name: String, type: UTType) {
    self.url = url
    self.name = name
    self.type = type
  }

  /// Copies a file of another app's to a new folder in `folder`.
  init(copying original: URL, named name: String? = nil, type: UTType? = nil, to folder: URL) throws {
    let name = name ?? original.lastPathComponent
    self.name = name
    self.type = type ?? UTType(filenameExtension: original.pathExtension) ?? .data
    url = try Self.place(for: name, in: folder)
    try FileManager.default.copyItem(at: original, to: url)
  }

  /// A new folder in `folder`, and the place of a file in it.
  static func place(for name: String, in folder: URL) throws -> URL {
    let own = folder.appending(path: UUID().uuidString)
    try FileManager.default.createDirectory(at: own, withIntermediateDirectories: true)
    return own.appending(path: safe(name))
  }

  /// A name can come from anywhere, and must not lead out of its folder or hide the file.
  static func safe(_ name: String) -> String {
    // Not by character: a slash with an accent on it is another character, but still a slash.
    var safe = String.UnicodeScalarView(
      name.unicodeScalars.suffix(200).map { $0 == "/" || $0 == ":" || Self.isControl($0) ? "_" : $0 })
    // iOS allows 255 bytes. The end says what kind of file it is.
    while String(safe).utf8.count > 200 { safe.removeFirst() }
    while safe.first == "." { safe.removeFirst() }
    return safe.isEmpty ? "file" : String(safe)
  }

  private static func isControl(_ scalar: Unicode.Scalar) -> Bool {
    scalar.properties.generalCategory == .control || scalar.properties.generalCategory == .format
  }

  func delete() { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
}

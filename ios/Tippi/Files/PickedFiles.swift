import Foundation

/// A file from this phone, as the page hears of it.
struct PhoneFile: Encodable, Equatable {
  let name: String
  let type: String
  let size: Int
  /// Where the page can read it. None if it is too large to send.
  let path: String?
}

/// Files from this phone that wait for the page to read them, each of them once.
@MainActor
final class PickedFiles {
  static let shared = PickedFiles()
  /// The most that a machine takes.
  static let largest = 50 * 1024 * 1024
  static let path = "/picked/"

  /// Everything that is on its way through the app. Whatever is still there at the next start is left over.
  let folder: URL
  private var waiting: [String: (file: LocalFile, isKept: Bool)] = [:]

  init(in folder: URL = .temporaryDirectory.appending(path: "files")) {
    self.folder = folder
    try? FileManager.default.removeItem(at: folder)
  }

  /// Takes over a file, or leaves it to whoever keeps it. The page can read it from now on.
  func add(_ file: LocalFile, isKept: Bool = false) -> PhoneFile {
    let size = file.size
    var path: String?
    if size <= Self.largest {
      let address = Self.path + Primitives.random(16).base64URL
      waiting[address] = (file, isKept)
      path = address
    } else if !isKept {
      file.delete()
    }
    let type = file.type.preferredMIMEType ?? "application/octet-stream"
    return PhoneFile(name: file.name, type: type, size: size, path: path)
  }

  /// Returns nil for anything but a file that hasn't been read yet.
  func take(_ path: String) -> Data? {
    guard let (file, isKept) = waiting.removeValue(forKey: path) else { return nil }
    // What is mapped stays readable after the file is gone.
    defer { if !isKept { file.delete() } }
    return try? Data(contentsOf: file.url, options: .mappedIfSafe)
  }
}

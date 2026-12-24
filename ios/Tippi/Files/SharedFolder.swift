import Foundation
import UniformTypeIdentifiers

/// Where the share extension leaves things for the app. The two have nothing else in common.
struct SharedFolder: Sendable {
  /// What the user shared at one time.
  struct Share: Sendable {
    let folder: URL
    let text: String
    let files: [LocalFile]

    var id: String { folder.lastPathComponent }
  }

  private struct Contents: Codable {
    struct File: Codable {
      let path: String
      let name: String
      let type: String
    }
    let text: String
    let files: [File]
  }

  private static let contents = "share.json"
  /// Ones that aren't complete, or never will be.
  private static let draft = ".draft-"
  private static let draftsLast: TimeInterval = 60 * 60

  let url: URL

  init(at url: URL) { self.url = url }

  /// Nil if this copy of the app was built without the App Group.
  init?() {
    let group = FileManager.default.containerURL(
      forSecurityApplicationGroupIdentifier: "group.dev.tippi.mobile")
    guard let group else { return nil }
    // Not with the caches, which iOS may empty when the phone is full.
    self.init(at: group.appending(path: "Library/Application Support/shares"))
  }

  /// A folder to put files in, until `add` completes it.
  func makeDraft() throws -> URL {
    let folder = url.appending(path: Self.draft + UUID().uuidString)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    var notInBackups = URLResourceValues()
    notInBackups.isExcludedFromBackup = true
    var all = url
    try all.setResourceValues(notInBackups)
    return folder
  }

  /// Leaves the files in this draft for the app, all at once.
  func add(_ draft: URL, text: String, files: [LocalFile]) throws {
    let files = files.map { file in
      let path = file.url.pathComponents.suffix(2).joined(separator: "/")
      return Contents.File(path: path, name: file.name, type: file.type.identifier)
    }
    try JSONEncoder().encode(Contents(text: text, files: files))
      .write(to: draft.appending(path: Self.contents))
    let name = draft.lastPathComponent.dropFirst(Self.draft.count)
    try FileManager.default.moveItem(at: draft, to: url.appending(path: String(name)))
  }

  /// What waits for the app, the oldest first. Also deletes what the extension never completed.
  func all() -> [Share] {
    let folders = (try? FileManager.default.contentsOfDirectory(
      at: url, includingPropertiesForKeys: [.creationDateKey])) ?? []
    let dated = folders.map { folder in
      (folder, (try? folder.resourceValues(forKeys: [.creationDateKey]))?.creationDate ?? .distantPast)
    }
    return dated.sorted { $0.1 < $1.1 }.compactMap { folder, date in
      guard folder.lastPathComponent.hasPrefix(Self.draft) else { return read(folder) }
      if date.timeIntervalSinceNow < -Self.draftsLast { try? FileManager.default.removeItem(at: folder) }
      return nil
    }
  }

  private func read(_ folder: URL) -> Share? {
    guard let data = try? Data(contentsOf: folder.appending(path: Self.contents)),
      let contents = try? JSONDecoder().decode(Contents.self, from: data)
    else {
      try? FileManager.default.removeItem(at: folder)
      return nil
    }
    let files = contents.files.map {
      LocalFile(url: folder.appending(path: $0.path), name: $0.name, type: UTType($0.type) ?? .data)
    }
    return Share(folder: folder, text: contents.text, files: files)
  }

  func delete(_ share: Share) { try? FileManager.default.removeItem(at: share.folder) }
}

extension SharedFolder {
  /// Keeps all of this for the app, or none of it. `words` are what the other app says about it. Returns false
  /// if some of it can't be kept, or if the task was cancelled.
  @MainActor
  func keep(_ items: [NSItemProvider], words: [String] = []) async -> Bool {
    guard let draft = try? makeDraft() else { return false }
    var files: [LocalFile] = []
    var texts: [String] = []
    do {
      for item in items {
        if let type = item.fileType {
          files.append(try await item.file(of: type, copiedTo: draft))
        } else if let text = await item.text() {
          texts.append(text)
        } else {
          // Such as a folder, or the address of something in another app.
          throw CocoaError(.fileReadUnsupportedScheme)
        }
      }
      // Many apps say the same twice.
      texts = words.filter { !$0.isEmpty && !texts.contains($0) } + texts
      guard !files.isEmpty || !texts.isEmpty else { throw CocoaError(.fileReadUnsupportedScheme) }
      try Task.checkCancellation()
      try add(draft, text: texts.joined(separator: "\n\n"), files: files)
      return true
    } catch {
      try? FileManager.default.removeItem(at: draft)
      return false
    }
  }
}

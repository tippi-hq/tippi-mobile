import Foundation

/// What other apps have shared with tippi, on its way to the page.
@MainActor
final class SharedInbox {
  static let shared = SharedInbox(SharedFolder(), files: .shared)

  private let folder: SharedFolder?
  private let files: PickedFiles
  private var seen: Set<URL> = []
  /// Shrunk, and ready for the page.
  private var ready: [(share: SharedFolder.Share, files: [LocalFile], unreadable: [String])] = []
  /// Called when there is something new for the page to ask for.
  var onArrival: () -> Void = {}

  init(_ folder: SharedFolder?, files: PickedFiles) {
    self.folder = folder
    self.files = files
  }

  /// Looks for what was shared while the app wasn't on screen.
  func look() async {
    for share in folder?.all() ?? [] where seen.insert(share.folder).inserted {
      var smaller: [LocalFile] = []
      var unreadable: [String] = []
      for file in share.files {
        do { smaller.append(try await prepare(file)) } catch { unreadable.append(file.name) }
      }
      ready.append((share, smaller, unreadable))
      onArrival()
    }
  }

  /// The share itself stays where it is until the page takes it, in case the app is closed before that.
  private func prepare(_ file: LocalFile) async throws -> LocalFile {
    let smaller = try await file.shrunk(in: files.folder)
    guard smaller.url == file.url else { return smaller }
    let place = try LocalFile.place(for: file.name, in: files.folder)
    try FileManager.default.copyItem(at: file.url, to: place)
    return LocalFile(url: place, name: file.name, type: file.type)
  }

  /// Hands over everything there is, once. Files that couldn't be read are only named.
  func take() -> (files: [PhoneFile], text: String, unreadable: [String]) {
    let taken = ready
    ready = []
    for share in taken { folder?.delete(share.share) }
    return (
      taken.flatMap(\.files).map(files.add),
      taken.map(\.share.text).filter { !$0.isEmpty }.joined(separator: "\n\n"),
      taken.flatMap(\.unreadable)
    )
  }
}

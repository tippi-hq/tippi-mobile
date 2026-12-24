import Foundation

/// What other apps have shared with tippi. It stays until the page has put it in a chat.
@MainActor
final class SharedInbox {
  static let shared = SharedInbox(SharedFolder(), files: .shared)

  /// All that there is. Files that couldn't be read are only named, and only once.
  struct Contents {
    var shares: [String] = []
    var files: [PhoneFile] = []
    var text = ""
    var unreadable: [String] = []
    /// Something is still being made smaller.
    var isWaiting = false
  }

  private struct Ready {
    let share: SharedFolder.Share
    var files: [LocalFile]
    var unreadable: [String]
  }

  private let folder: SharedFolder?
  private let files: PickedFiles
  private var seen: Set<URL> = []
  private var ready: [Ready] = []
  private var preparing = 0
  /// Called when there is something new for the page to ask for.
  var onChange: () -> Void = {}

  init(_ folder: SharedFolder?, files: PickedFiles) {
    self.folder = folder
    self.files = files
  }

  /// Looks for what was shared while the app wasn't on screen.
  func look() async {
    let new = (folder?.all() ?? []).filter { seen.insert($0.folder).inserted }
    guard !new.isEmpty else { return }
    preparing += new.count
    onChange()
    for share in new {
      var next = Ready(share: share, files: [], unreadable: [])
      for file in share.files {
        do { next.files.append(try await file.shrunk(in: files.folder)) } catch {
          next.unreadable.append(file.name)
        }
      }
      ready.append(next)
      preparing -= 1
      onChange()
    }
  }

  func contents() -> Contents {
    defer { for index in ready.indices { ready[index].unreadable = [] } }
    return Contents(
      shares: ready.map(\.share.id),
      files: ready.flatMap(\.files).map { files.add($0, isKept: true) },
      text: ready.map(\.share.text).filter { !$0.isEmpty }.joined(separator: "\n\n"),
      unreadable: ready.flatMap(\.unreadable), isWaiting: preparing > 0)
  }

  /// Deletes these. The page has put them in a chat, or the user doesn't want them.
  func drop(_ shares: [String]) {
    let dropped = ready.filter { shares.contains($0.share.id) }
    guard !dropped.isEmpty else { return }
    ready.removeAll { shares.contains($0.share.id) }
    for each in dropped {
      for file in each.files { file.delete() }
      folder?.delete(each.share)
    }
    if !ready.isEmpty { onChange() }
  }
}

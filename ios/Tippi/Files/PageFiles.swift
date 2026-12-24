import Foundation

/// Where the user picks, sees and saves files.
@MainActor
protocol FileScreen: AnyObject {
  /// Copies what the user picks to `folder`. Files that couldn't be read are only named.
  func pick(from source: PageMessage.Source, to folder: URL) async -> (files: [LocalFile], unreadable: [String])
  /// Returns once the user has closed it.
  func open(_ file: URL) async -> Bool
  /// Returns whether the user saved it.
  func save(_ file: URL) async -> Bool
  func say(unreadable names: [String])
}

/// Files between the page and the rest of the phone. docs/architecture.md describes what is said about them.
@MainActor
final class PageFiles {
  private let machine: DeviceID
  private weak var phone: (any Asking)?
  private let screen: any FileScreen
  private let files: PickedFiles
  private let inbox: SharedInbox

  init(
    of machine: DeviceID, on phone: any Asking, screen: any FileScreen, files: PickedFiles = .shared,
    inbox: SharedInbox = .shared
  ) {
    self.machine = machine
    self.phone = phone
    self.screen = screen
    self.files = files
    self.inbox = inbox
  }

  /// What the user picked, none if they changed their mind. Photos and videos are shrunk, unless `original`.
  func pick(from source: PageMessage.Source, original: Bool) async -> [PhoneFile] {
    let picked = await screen.pick(from: source, to: files.folder)
    var unreadable = picked.unreadable
    var ready: [PhoneFile] = []
    for file in picked.files {
      // Whoever picks a file rather than a photo wants that very file.
      guard !original, source != .files else {
        ready.append(files.add(file))
        continue
      }
      do {
        let smaller = try await file.shrunk(in: files.folder)
        if smaller.url != file.url { file.delete() }
        ready.append(files.add(smaller))
      } catch {
        file.delete()
        unreadable.append(file.name)
      }
    }
    if !unreadable.isEmpty { screen.say(unreadable: unreadable) }
    return ready
  }

  /// What other apps have shared, once.
  func shared() -> (files: [PhoneFile], text: String) {
    let all = inbox.take()
    if !all.unreadable.isEmpty { screen.say(unreadable: all.unreadable) }
    return (all.files, all.text)
  }

  /// Opens or saves a file of the machine's.
  func hand(_ path: String, named name: String, to ask: PageMessage.AboutFile) async -> FileAnswer.Status {
    guard path.hasPrefix("/v1/projects/"), let phone,
      let place = try? LocalFile.place(for: name, in: files.folder)
    else { return .failed }
    // The system has made its own copy by then.
    defer { try? FileManager.default.removeItem(at: place.deletingLastPathComponent()) }
    do {
      try await phone.downloadFile(path, from: machine, to: place)
    } catch DownloadError.tooLarge {
      return .tooLarge
    } catch {
      return .failed
    }
    switch ask {
    case .open: return await screen.open(place) ? .done : .failed
    case .save: return await screen.save(place) ? .done : .cancelled
    }
  }
}

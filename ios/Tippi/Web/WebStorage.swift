import Foundation
import WebKit

/// Where the web UIs of the paired machines are kept, each apart from the others.
@MainActor
struct WebStorage {
  private let root: URL

  init(in root: URL = .applicationSupportDirectory.appending(path: "web")) { self.root = root }

  func folder(for machine: DeviceID) -> URL { root.appending(path: name(machine).uuidString) }

  func websiteData(for machine: DeviceID) -> WKWebsiteDataStore {
    WKWebsiteDataStore(forIdentifier: name(machine))
  }

  /// Deletes what is left of machines that aren't paired any more.
  func deleteAll(besides machines: [DeviceID]) async {
    let kept = Set(machines.map(name))
    let folders = (try? FileManager.default.contentsOfDirectory(atPath: root.path)) ?? []
    for folder in folders where !kept.contains(where: { $0.uuidString == folder }) {
      try? FileManager.default.removeItem(at: root.appending(path: folder))
    }
    // WebKit crashes when this list is the first thing it is asked for. Making any store starts it.
    _ = WKWebsiteDataStore.nonPersistent()
    for identifier in await WKWebsiteDataStore.allDataStoreIdentifiers where !kept.contains(identifier) {
      // It fails while a page still uses it. When the app starts again, none does.
      try? await WKWebsiteDataStore.remove(forIdentifier: identifier)
    }
  }

  private func name(_ machine: DeviceID) -> UUID {
    let bytes = machine.bytes
    return UUID(
      uuid: (
        bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7], bytes[8],
        bytes[9], bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15]
      ))
  }
}

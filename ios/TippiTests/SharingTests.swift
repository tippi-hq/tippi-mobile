import Foundation
import Testing
import UIKit
import UniformTypeIdentifiers

@testable import Tippi

/// From another app's share sheet to the page.
@MainActor
@Suite(.timeLimit(.minutes(1))) struct SharingTests {
  private let folder = URL.temporaryDirectory.appending(path: UUID().uuidString)
  private let shares: SharedFolder
  private let picked: PickedFiles
  private let inbox: SharedInbox

  init() throws {
    shares = SharedFolder(at: folder.appending(path: "shares"))
    picked = PickedFiles(in: folder.appending(path: "files"))
    inbox = SharedInbox(shares, files: picked)
  }

  /// Made anew each time, as another app would.
  private func file(_ name: String, _ content: String) throws -> NSItemProvider {
    let url = try LocalFile.place(for: name, in: folder.appending(path: "other app"))
    try Data(content.utf8).write(to: url)
    return try #require(NSItemProvider(contentsOf: url))
  }

  private var waiting: [String] { (try? FileManager.default.contentsOfDirectory(atPath: shares.url.path)) ?? [] }

  @Test func filesLinksAndTextAreKeptApart() async throws {
    let link = NSItemProvider(object: try #require(URL(string: "https://example.com/a")) as NSURL)
    let text = NSItemProvider(object: "Look at this" as NSString)
    let kept = await shares.keep([try file("a.txt", "one"), text, link, try file("b.pdf", "two")])
    #expect(kept)
    await inbox.look()
    let taken = inbox.take()
    #expect(taken.files.map(\.name) == ["a.txt", "b.pdf"])
    #expect(taken.files.map(\.type) == ["text/plain", "application/pdf"])
    #expect(taken.files.compactMap(\.path).compactMap(picked.take) == [Data("one".utf8), Data("two".utf8)])
    #expect(taken.text == "Look at this\n\nhttps://example.com/a")
    #expect(waiting.isEmpty)
  }

  @Test func anImageFromAWebsiteIsAnImage() async throws {
    let image = NSItemProvider(object: try #require(UIImage(systemName: "star")))
    image.registerObject(try #require(URL(string: "https://example.com/a")) as NSURL, visibility: .all)
    #expect(image.fileType?.conforms(to: .image) == true)
  }

  /// Some apps leave out the ending, and some dots are not one.
  @Test(arguments: ["report", "report.pdf", "v1.2"])
  func aFileKeepsItsNameAndGetsAnEnding(name: String) async throws {
    let item = try file("a.pdf", "one")
    item.suggestedName = name
    let copy = try await item.file(of: .pdf, copiedTo: folder)
    #expect(copy.name == (name == "report.pdf" ? name : name + ".pdf"))
  }

  @Test func aFolderIsRefusedRatherThanLeftOut() async throws {
    let other = folder.appending(path: "a folder")
    try FileManager.default.createDirectory(at: other, withIntermediateDirectories: true)
    let shared = try #require(NSItemProvider(contentsOf: other))
    #expect(await !shares.keep([try file("a.txt", "one"), shared]))
    #expect(waiting.isEmpty)
  }

  /// Addresses of other apps, or of files, are no use to an agent.
  @Test func onlyWebAddressesAreLinks() async throws {
    let link = NSItemProvider(object: try #require(URL(string: "tippi://pair?v=1")) as NSURL)
    #expect(await !shares.keep([link]))
    #expect(waiting.isEmpty)
  }

  @Test func theUserMayShareMoreBeforeOpeningTheApp() async throws {
    var arrivals = 0
    inbox.onArrival = { arrivals += 1 }
    for text in ["one", "two"] { #expect(await shares.keep([NSItemProvider(object: text as NSString)])) }
    await inbox.look()
    await inbox.look()
    #expect(arrivals == 2)
    #expect(inbox.take().text == "one\n\ntwo")
    #expect(inbox.take().text.isEmpty)
  }

  @Test func aShareSurvivesUntilThePageHasTakenIt() async throws {
    #expect(await shares.keep([try file("a.txt", "one")]))
    await inbox.look()
    // The app was closed, and starts again.
    let next = SharedInbox(shares, files: PickedFiles(in: picked.folder))
    await next.look()
    #expect(next.take().files.map(\.name) == ["a.txt"])
  }

  @Test func whatCannotBeReadIsNamed() async throws {
    #expect(await shares.keep([try file("a.jpg", "not a photo"), try file("b.txt", "one")]))
    await inbox.look()
    let taken = inbox.take()
    #expect(taken.unreadable == ["a.jpg"])
    #expect(taken.files.map(\.name) == ["b.txt"])
  }

  @Test func whatWasNeverFinishedIsLeftOutAndDeletedInTime() async throws {
    let draft = try shares.makeDraft()
    #expect(shares.all().isEmpty && waiting.count == 1)
    try FileManager.default.setAttributes(
      [.creationDate: Date.now.addingTimeInterval(-7200)], ofItemAtPath: draft.path)
    #expect(shares.all().isEmpty && waiting.isEmpty)
  }

  /// Both sides need the App Group, or nothing that is shared would arrive.
  @Test func theAppAndItsExtensionHaveAFolderInCommon() throws {
    #expect(SharedFolder() != nil)
    let plugIns = try #require(Bundle.main.builtInPlugInsURL)
    let share = try #require(Bundle(url: plugIns.appending(path: "TippiShare.appex")))
    #expect(share.bundleIdentifier == "dev.tippi.mobile.share")
  }
}

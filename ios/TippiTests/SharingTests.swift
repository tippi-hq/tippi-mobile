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
    let contents = inbox.contents()
    #expect(contents.files.map(\.name) == ["a.txt", "b.pdf"])
    #expect(contents.files.map(\.type) == ["text/plain", "application/pdf"])
    #expect(contents.files.compactMap(\.path).compactMap(picked.take) == [Data("one".utf8), Data("two".utf8)])
    #expect(contents.text == "Look at this\n\nhttps://example.com/a")
    #expect(waiting == contents.shares)
    inbox.drop(contents.shares)
    #expect(waiting.isEmpty && inbox.contents().shares.isEmpty)
  }

  @Test func whatTheOtherAppSaysIsKeptOnce() async throws {
    let text = NSItemProvider(object: "Look at this" as NSString)
    #expect(await shares.keep([text, try file("a.txt", "one")], words: ["Look at this", "A title", ""]))
    #expect(shares.all().map(\.text) == ["A title\n\nLook at this"])
  }

  /// `.ts` is a kind of video, and also TypeScript.
  @Test(arguments: ["app.ts", "a.mkv", "a.psd", "a.jpg", "a.xyz", "Makefile"])
  func whatIsNoPhotoOrVideoAfterAllStaysAsItIs(name: String) async throws {
    #expect(await shares.keep([try file(name, "let a = 1")]))
    await inbox.look()
    let contents = inbox.contents()
    #expect(contents.files.map(\.name) == [name] && contents.unreadable.isEmpty)
    #expect(contents.files.first?.path.flatMap(picked.take) == Data("let a = 1".utf8))
  }

  @Test func aShareThatWasCancelledIsNotAdded() async throws {
    let item = try file("a.txt", "one")
    let keeping = Task { await shares.keep([item]) }
    keeping.cancel()
    #expect(await !keeping.value)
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
    // Nothing is left out without a word.
    #expect(await !shares.keep([NSItemProvider(object: "Look" as NSString), link]))
    #expect(waiting.isEmpty)
  }

  @Test func theUserMayShareMoreBeforeOpeningTheApp() async throws {
    var changes: [Bool] = []
    inbox.onChange = { [inbox] in changes.append(inbox.contents().isWaiting) }
    for text in ["one", "two"] { #expect(await shares.keep([NSItemProvider(object: text as NSString)])) }
    await inbox.look()
    await inbox.look()
    #expect(changes == [true, true, false])
    let contents = inbox.contents()
    #expect(contents.text == "one\n\ntwo")
    // The page hears that there is more.
    inbox.drop([try #require(contents.shares.first)])
    #expect(waiting == [contents.shares[1]])
    #expect(changes.count == 4)
    #expect(inbox.contents().text == "two")
  }

  @Test func aShareIsThereUntilThePageHasPutItInAChat() async throws {
    #expect(await shares.keep([try file("a.txt", "one")]))
    await inbox.look()
    // The page was loaded again before the user picked a chat, or it is the page of another machine.
    for _ in 1...2 {
      #expect(inbox.contents().files.first?.path.flatMap(picked.take) == Data("one".utf8))
    }
    // The app was closed, and starts again.
    let files = PickedFiles(in: picked.folder)
    let next = SharedInbox(shares, files: files)
    await next.look()
    let contents = next.contents()
    #expect(contents.files.first?.path.flatMap(files.take) == Data("one".utf8))
    next.drop(contents.shares)
    #expect(waiting.isEmpty)
  }

  @Test func whatIsTooLargeStaysUntilItIsDropped() async throws {
    #expect(await shares.keep([try file("a.bin", String(repeating: "a", count: PickedFiles.largest + 1))]))
    await inbox.look()
    for _ in 1...2 { #expect(inbox.contents().files.map(\.path) == [nil]) }
    #expect(waiting.count == 1)
  }

  @Test func whatWasNeverFinishedIsLeftOutAndDeletedInTime() async throws {
    let draft = try shares.makeDraft()
    #expect(shares.all().isEmpty && waiting.count == 1)
    try FileManager.default.setAttributes(
      [.creationDate: Date.now.addingTimeInterval(-7200)], ofItemAtPath: draft.path)
    #expect(shares.all().isEmpty && waiting.isEmpty)
  }

  @Test func whatWaitsIsNotInABackup() async throws {
    #expect(await shares.keep([NSItemProvider(object: "one" as NSString)]))
    #expect(try shares.url.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
  }

  /// Both sides need the App Group, or nothing that is shared would arrive.
  @Test func theAppAndItsExtensionHaveAFolderInCommon() throws {
    #expect(SharedFolder() != nil)
    let plugIns = try #require(Bundle.main.builtInPlugInsURL)
    let share = try #require(Bundle(url: plugIns.appending(path: "TippiShare.appex")))
    #expect(share.bundleIdentifier == "dev.tippi.mobile.share")
  }
}

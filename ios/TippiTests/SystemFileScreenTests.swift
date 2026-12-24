import QuickLook
import Testing
import UIKit

@testable import Tippi

/// The system's own screens, in the app that runs the tests.
@MainActor
@Suite(.timeLimit(.minutes(1)), .serialized) struct SystemFileScreenTests {
  private let root: UIViewController
  private let screen: SystemFileScreen
  private let file: URL

  init() async throws {
    let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
    root = try #require(scenes.first?.windows.first?.rootViewController)
    screen = SystemFileScreen(on: root.view)
    file = try LocalFile.place(for: "a.txt", in: .temporaryDirectory)
    try Data("answer".utf8).write(to: file)
  }

  private func shown<Kind: UIViewController>(_ kind: Kind.Type) async throws -> Kind {
    while true {
      if let shown = root.presentedViewController as? Kind, !shown.isBeingPresented { return shown }
      try await Task.sleep(for: .milliseconds(20))
    }
  }

  private func close() async {
    await withCheckedContinuation { done in root.dismiss(animated: false) { done.resume() } }
  }

  @Test func aFileIsShownUntilTheUserClosesIt() async throws {
    var isDone = false
    let opening = Task {
      let isShown = await screen.open(file)
      isDone = true
      return isShown
    }
    let preview = try await shown(QLPreviewController.self)
    #expect(preview.currentPreviewItem?.previewItemURL == file)
    #expect(!isDone)
    screen.previewControllerDidDismiss(preview)
    #expect(await opening.value)
    await close()
  }

  @Test func theUserSavesAFileOrNot() async throws {
    for saves in [true, false] {
      let saving = Task { await screen.save(file) }
      let picker = try await shown(UIDocumentPickerViewController.self)
      if saves { screen.documentPicker(picker, didPickDocumentsAt: [file]) } else {
        screen.documentPickerWasCancelled(picker)
      }
      #expect(await saving.value == saves)
      await close()
    }
  }

  /// A tapped notification may close it, and the page would otherwise never be able to open another.
  @Test func whatSomethingElseClosedDoesNotBlockTheNext() async throws {
    let first = Task { await screen.save(file) }
    _ = try await shown(UIDocumentPickerViewController.self)
    #expect(await !screen.save(file))
    await close()
    let second = Task { await screen.save(file) }
    #expect(await !first.value)
    let picker = try await shown(UIDocumentPickerViewController.self)
    screen.documentPicker(picker, didPickDocumentsAt: [file])
    #expect(await second.value)
    await close()
  }

  @Test func whatSomethingElseClosedIsOverByItself() async throws {
    let opening = Task { await screen.open(file) }
    _ = try await shown(QLPreviewController.self)
    await close()
    #expect(await opening.value)
  }

  @Test func aPhotoIsNamedAfterWhenItWasTaken() throws {
    let zone = try #require(TimeZone(identifier: "Europe/Amsterdam"))
    let date = Date(timeIntervalSince1970: 1_798_120_249)
    #expect(SystemFileScreen.photoName(at: date, in: zone) == "Photo 2026-12-24 145049.jpg")
  }
}

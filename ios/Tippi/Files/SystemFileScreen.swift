import AVFoundation
import PhotosUI
import QuickLook
import UIKit

/// The system's own pickers and previews, on top of a view.
@MainActor
final class SystemFileScreen: NSObject, FileScreen {
  private enum Outcome {
    case items([NSItemProvider])
    case photo(UIImage)
    case files([URL])
    case nothing
  }

  private weak var view: UIView?
  /// What is open, who waits for it, and what came of it.
  private weak var shown: UIViewController?
  private var hasAppeared = false
  private var waiting: CheckedContinuation<Void, Never>?
  private var outcome = Outcome.nothing
  private var preview: URL?

  init(on view: UIView) { self.view = view }

  func pick(from source: PageMessage.Source, to folder: URL) async -> (files: [LocalFile], unreadable: [String]) {
    switch source {
    case .photos: return await pickPhotos(to: folder)
    case .camera: return await takePhoto(to: folder)
    case .files: return await pickFiles(to: folder)
    }
  }

  private func pickPhotos(to folder: URL) async -> (files: [LocalFile], unreadable: [String]) {
    var configuration = PHPickerConfiguration()
    configuration.filter = .any(of: [.images, .videos])
    configuration.selectionLimit = 0
    // The app converts them itself, or sends them as they are.
    configuration.preferredAssetRepresentationMode = .current
    let picker = PHPickerViewController(configuration: configuration)
    picker.delegate = self
    guard case .items(let items) = await show(picker) else { return ([], []) }
    var files: [LocalFile] = []
    var unreadable: [String] = []
    for item in items {
      do {
        guard let type = item.fileType else { throw CocoaError(.fileReadUnknown) }
        files.append(try await item.file(of: type, copiedTo: folder))
      } catch {
        unreadable.append(item.suggestedName ?? "A photo")
      }
    }
    return (files, unreadable)
  }

  private func takePhoto(to folder: URL) async -> (files: [LocalFile], unreadable: [String]) {
    guard UIImagePickerController.isSourceTypeAvailable(.camera) else { return ([], []) }
    guard await AVCaptureDevice.requestAccess(for: .video) else {
      sayCameraIsOff()
      return ([], [])
    }
    let camera = UIImagePickerController()
    camera.sourceType = .camera
    camera.delegate = self
    guard case .photo(let photo) = await show(camera) else { return ([], []) }
    let name = Self.photoName(at: .now)
    guard let content = photo.jpegData(compressionQuality: 0.9),
      let place = try? LocalFile.place(for: name, in: folder), (try? content.write(to: place)) != nil
    else { return ([], [name]) }
    return ([LocalFile(url: place, name: name, type: .jpeg)], [])
  }

  static func photoName(at date: Date, in zone: TimeZone = .current) -> String {
    let format = Date.VerbatimFormatStyle(
      format: """
        \(year: .defaultDigits)-\(month: .twoDigits)-\(day: .twoDigits) \
        \(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased))\(minute: .twoDigits)\(second: .twoDigits)
        """, timeZone: zone, calendar: Calendar(identifier: .gregorian))
    return "Photo \(date.formatted(format)).jpg"
  }

  private func pickFiles(to folder: URL) async -> (files: [LocalFile], unreadable: [String]) {
    let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.data], asCopy: true)
    picker.allowsMultipleSelection = true
    picker.delegate = self
    guard case .files(let picked) = await show(picker) else { return ([], []) }
    var files: [LocalFile] = []
    var unreadable: [String] = []
    for url in picked {
      do { files.append(try LocalFile(copying: url, to: folder)) } catch {
        unreadable.append(url.lastPathComponent)
      }
      try? FileManager.default.removeItem(at: url)
    }
    return (files, unreadable)
  }

  func open(_ file: URL) async -> Bool {
    let controller = QLPreviewController()
    preview = file
    controller.dataSource = self
    controller.delegate = self
    // Closing it is all the user can do there, or use the share sheet that comes with it.
    return await isShown(controller)
  }

  func save(_ file: URL) async -> Bool {
    let picker = UIDocumentPickerViewController(forExporting: [file], asCopy: true)
    picker.delegate = self
    if case .files = await show(picker) { return true }
    return false
  }

  func say(unreadable names: [String]) {
    say("Couldn't read \(names.formatted())", "Nothing of it was sent.")
  }

  private func sayCameraIsOff() {
    let settings = UIAlertAction(title: "Open Settings", style: .default) { _ in
      guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
      UIApplication.shared.open(url)
    }
    say("tippi isn't allowed to use the camera", "You can change that in Settings.", settings)
  }

  private func say(_ title: String, _ detail: String, _ action: UIAlertAction? = nil) {
    let alert = UIAlertController(title: title, message: detail, preferredStyle: .alert)
    alert.addAction(UIAlertAction(title: "OK", style: .cancel))
    if let action { alert.addAction(action) }
    top?.present(alert, animated: true)
  }

  // MARK: Showing one thing at a time

  private var top: UIViewController? {
    var top = view?.window?.rootViewController
    while let next = top?.presentedViewController, !next.isBeingDismissed { top = next }
    return top
  }

  private func show(_ controller: UIViewController) async -> Outcome {
    outcome = .nothing
    guard await isShown(controller) else { return .nothing }
    return outcome
  }

  /// Shows it until the user is done with it. Returns false if it couldn't be shown.
  private func isShown(_ controller: UIViewController) async -> Bool {
    if hasAppeared, shown?.presentingViewController == nil { end() }
    guard waiting == nil, let top else { return false }
    hasAppeared = false
    top.present(controller, animated: true) { self.hasAppeared = true }
    let watch = Task { try await endWhenGone(controller) }
    defer { watch.cancel() }
    // A swipe closes it too.
    if !(controller is QLPreviewController) { controller.presentationController?.delegate = self }
    shown = controller
    await withCheckedContinuation { waiting = $0 }
    return hasAppeared
  }

  /// The system doesn't say when something else closed it, such as a tapped notification, or when it couldn't be
  /// shown at all because the app was leaving the screen.
  private func endWhenGone(_ controller: UIViewController) async throws {
    var secondsGone = 0
    // The first preview after a start can take several seconds, and what the user picked arrives just after closing.
    while secondsGone < (hasAppeared ? 2 : 10) {
      try await Task.sleep(for: .seconds(1))
      secondsGone = controller.presentingViewController == nil ? secondsGone + 1 : 0
    }
    if shown === controller { end() }
  }

  private func end(_ outcome: Outcome = .nothing) {
    self.outcome = outcome
    let waiting = waiting
    self.waiting = nil
    waiting?.resume()
  }
}

extension SystemFileScreen: UIAdaptivePresentationControllerDelegate {
  func presentationControllerDidDismiss(_ controller: UIPresentationController) { end() }
}

extension SystemFileScreen: PHPickerViewControllerDelegate {
  func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
    picker.dismiss(animated: true) { self.end(.items(results.map(\.itemProvider))) }
  }
}

extension SystemFileScreen: UIImagePickerControllerDelegate, UINavigationControllerDelegate {
  func imagePickerController(
    _ picker: UIImagePickerController,
    didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]
  ) {
    let photo = info[.originalImage] as? UIImage
    picker.dismiss(animated: true) { self.end(photo.map { .photo($0) } ?? .nothing) }
  }

  func imagePickerControllerDidCancel(_ picker: UIImagePickerController) {
    picker.dismiss(animated: true) { self.end() }
  }
}

extension SystemFileScreen: UIDocumentPickerDelegate {
  func documentPicker(_ picker: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
    end(.files(urls))
  }

  func documentPickerWasCancelled(_ picker: UIDocumentPickerViewController) { end() }
}

// QuickLook calls its delegate on the main thread, but its headers don't say so.
extension SystemFileScreen: QLPreviewControllerDataSource, @preconcurrency QLPreviewControllerDelegate {
  func numberOfPreviewItems(in controller: QLPreviewController) -> Int { preview == nil ? 0 : 1 }

  func previewController(_ controller: QLPreviewController, previewItemAt index: Int) -> any QLPreviewItem {
    (preview ?? .temporaryDirectory) as NSURL
  }

  func previewControllerDidDismiss(_ controller: QLPreviewController) { end() }
}

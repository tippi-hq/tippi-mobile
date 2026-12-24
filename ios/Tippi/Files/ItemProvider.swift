import Foundation
import UniformTypeIdentifiers

/// What the photo picker and other apps hand over.
extension NSItemProvider {
  private static let media: [UTType] = [.image, .movie, .audio, .pdf]

  /// The kind of file it is, or nil if it is a link or a piece of text.
  var fileType: UTType? {
    let types = registeredTypeIdentifiers.compactMap { UTType($0) }
    // Links come as data too. An image from a website brings its address along.
    if let media = types.first(where: { type in Self.media.contains { type.conforms(to: $0) } }) {
      return media
    }
    let isText = canLoadObject(ofClass: NSURL.self) || canLoadObject(ofClass: NSString.self)
    guard types.contains(.fileURL) || !isText else { return nil }
    // iOS makes up a type for a file of a kind it doesn't know. A folder has one of its own.
    return types.first { !$0.conforms(to: .url) && ($0.conforms(to: .data) || $0.isDynamic) }
  }

  /// Copies the file to a new folder in `folder`.
  @MainActor
  func file(of type: UTType, copiedTo folder: URL) async throws -> LocalFile {
    let suggested = suggestedName
    let hasAddress = suggested == nil && hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
    let original = hasAddress ? await address()?.lastPathComponent : nil
    return try await withCheckedThrowingContinuation { continuation in
      _ = loadFileRepresentation(forTypeIdentifier: type.identifier) { url, error in
        // The original is gone as soon as this returns.
        continuation.resume(
          with: Result {
            guard let url else { throw error ?? CocoaError(.fileReadUnknown) }
            let name = original ?? suggested.map { Self.name($0, like: url, of: type) }
            return try LocalFile(copying: url, named: name, type: type, to: folder)
          })
      }
    }
  }

  /// The copy may be called after its kind only. The name that comes with it may lack the ending.
  private static func name(_ suggested: String, like copy: URL, of type: UTType) -> String {
    let ending = (suggested as NSString).pathExtension
    let isComplete = UTType(filenameExtension: ending)?.conforms(to: type) ?? false
    return isComplete || copy.pathExtension.isEmpty ? suggested : "\(suggested).\(copy.pathExtension)"
  }

  @MainActor
  private func address() async -> URL? {
    await withCheckedContinuation { continuation in
      _ = loadObject(ofClass: URL.self) { url, _ in continuation.resume(returning: url) }
    }
  }

  /// A web address or a piece of text, or nil if it is neither.
  @MainActor
  func text() async -> String? {
    if canLoadObject(ofClass: URL.self) {
      return await address().flatMap { ["http", "https"].contains($0.scheme) ? $0.absoluteString : nil }
    }
    guard canLoadObject(ofClass: String.self) else { return nil }
    return await withCheckedContinuation { continuation in
      _ = loadObject(ofClass: String.self) { text, _ in continuation.resume(returning: text) }
    }
  }
}

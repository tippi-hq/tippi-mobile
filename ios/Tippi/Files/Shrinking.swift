import AVFoundation
import ImageIO
import UIKit
import UniformTypeIdentifiers

/// Makes photos and videos small enough for a phone's connection. That also leaves out where they were taken.
extension LocalFile {
  private static let mostPixels = 2000
  /// Others lose something as a photo: a GIF its movement, a drawing its layers.
  private static let photos: [UTType] = [.jpeg, .png, .heic, .heif, .webP, .bmp, .rawImage]

  /// A smaller copy in `folder`, or the file itself if it is neither a photo nor a video.
  func shrunk(in folder: URL) async throws -> LocalFile {
    // What the other app calls it says little: `.ts` is a kind of video, and also TypeScript. And a photo by
    // another name says where it was taken too.
    let isPhoto = isPhoto
    if !isPhoto { guard await isReadableVideo else { return self } }
    let small = try place(as: isPhoto ? .jpeg : .mpeg4Movie, in: folder)
    do {
      if isPhoto { try shrinkPhoto(to: small.url) } else { try await shrinkVideo(to: small.url) }
      return small
    } catch {
      small.delete()
      throw error
    }
  }

  private var isPhoto: Bool {
    guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
      let type = CGImageSourceGetType(source).flatMap({ UTType($0 as String) }),
      Self.photos.contains(where: { type.conforms(to: $0) })
    else { return false }
    return CGImageSourceCreateImageAtIndex(source, CGImageSourceGetPrimaryImageIndex(source), nil) != nil
  }

  private var isReadableVideo: Bool {
    get async {
      guard type.conforms(to: .movie) else { return false }
      let video = AVURLAsset(url: url)
      guard let tracks = try? await video.loadTracks(withMediaType: .video), !tracks.isEmpty else { return false }
      return (try? await video.load(.isExportable)) ?? false
    }
  }

  private func shrinkPhoto(to place: URL) throws {
    let options: [CFString: Any] = [
      kCGImageSourceCreateThumbnailFromImageAlways: true,
      kCGImageSourceCreateThumbnailWithTransform: true,
      kCGImageSourceThumbnailMaxPixelSize: Self.mostPixels,
    ]
    guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
      let image = CGImageSourceCreateThumbnailAtIndex(
        source, CGImageSourceGetPrimaryImageIndex(source), options as CFDictionary),
      let target = CGImageDestinationCreateWithURL(
        place as CFURL, UTType.jpeg.identifier as CFString, 1, nil)
    else { throw CocoaError(.fileReadCorruptFile) }
    let quality = [kCGImageDestinationLossyCompressionQuality: 0.8]
    CGImageDestinationAddImage(target, Self.onWhite(image), quality as CFDictionary)
    guard CGImageDestinationFinalize(target) else { throw CocoaError(.fileWriteUnknown) }
  }

  /// A JPEG has no transparency, and black would hide the text of many a screenshot or drawing.
  private static func onWhite(_ image: CGImage) -> CGImage {
    if [.none, .noneSkipFirst, .noneSkipLast].contains(image.alphaInfo) { return image }
    let context = CGContext(
      data: nil, width: image.width, height: image.height, bitsPerComponent: 8, bytesPerRow: 0,
      space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)
    let all = CGRect(x: 0, y: 0, width: image.width, height: image.height)
    context?.setFillColor(gray: 1, alpha: 1)
    context?.fill(all)
    context?.draw(image, in: all)
    return context?.makeImage() ?? image
  }

  private func shrinkVideo(to place: URL) async throws {
    try await Self.againWhenInterrupted {
      try? FileManager.default.removeItem(at: place)
      try await exportVideo(to: place)
    }
  }

  /// iOS stops this work when the app leaves the screen.
  static func againWhenInterrupted(_ work: () async throws -> Void) async throws {
    while true {
      do {
        return try await work()
      } catch let error as AVError where error.code == .operationInterrupted {
        repeat { try await Task.sleep(for: .milliseconds(500)) } while await !isOnScreen
      }
    }
  }

  @MainActor private static var isOnScreen: Bool { UIApplication.shared.applicationState == .active }

  private func exportVideo(to place: URL) async throws {
    // It never makes a video larger than it was.
    guard
      let export = AVAssetExportSession(
        asset: AVURLAsset(url: url), presetName: AVAssetExportPreset1280x720)
    else { throw CocoaError(.fileReadCorruptFile) }
    export.outputURL = place
    export.outputFileType = .mp4
    export.shouldOptimizeForNetworkUse = true
    export.metadataItemFilter = .forSharing()
    await export.export()
    guard export.status == .completed else { throw export.error ?? CocoaError(.fileWriteUnknown) }
  }

  private func place(as type: UTType, in folder: URL) throws -> LocalFile {
    let stem = (name as NSString).deletingPathExtension
    let name = "\(stem).\(type == .jpeg ? "jpg" : "mp4")"
    return LocalFile(url: try Self.place(for: name, in: folder), name: name, type: type)
  }
}

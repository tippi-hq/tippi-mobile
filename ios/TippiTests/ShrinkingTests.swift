import AVFoundation
import ImageIO
import Testing
import UniformTypeIdentifiers

@testable import Tippi

/// Photos and videos on their way to a machine.
@Suite(.timeLimit(.minutes(1))) struct ShrinkingTests {
  private let folder = URL.temporaryDirectory.appending(path: UUID().uuidString)

  /// A photo as a camera makes it: lying on its side, and saying where it was taken.
  private func photo(_ type: UTType, width: Int, height: Int, isClear: Bool = false) throws -> LocalFile {
    let name = "IMG_1.\(try #require(type.preferredFilenameExtension))"
    let url = try LocalFile.place(for: name, in: folder)
    let context = try #require(
      CGContext(
        data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
        space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
    if !isClear {
      context.setFillColor(red: 1, green: 0, blue: 0, alpha: 1)
      context.fill(CGRect(x: 0, y: 0, width: width, height: height))
    }
    let target = try #require(
      CGImageDestinationCreateWithURL(url as CFURL, type.identifier as CFString, 1, nil))
    let properties: [CFString: Any] = [
      kCGImagePropertyOrientation: 6,
      kCGImagePropertyGPSDictionary: [kCGImagePropertyGPSLatitude: 52.37, kCGImagePropertyGPSLatitudeRef: "N"],
    ]
    CGImageDestinationAddImage(target, try #require(context.makeImage()), properties as CFDictionary)
    #expect(CGImageDestinationFinalize(target))
    return LocalFile(url: url, name: name, type: type)
  }

  private func properties(_ file: LocalFile) throws -> [CFString: Any] {
    let source = try #require(CGImageSourceCreateWithURL(file.url as CFURL, nil))
    return try #require(CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any])
  }

  @Test(arguments: [
    (4000, 3000, 1500, 2000), (300, 200, 200, 300),
  ]) func aPhotoBecomesASmallJPEGThatSaysNothingOfThePlace(
    width: Int, height: Int, newWidth: Int, newHeight: Int
  ) async throws {
    let original = try photo(.jpeg, width: width, height: height)
    #expect(try properties(original)[kCGImagePropertyGPSDictionary] != nil)
    let small = try await original.shrunk(in: folder)
    #expect(small.name == "IMG_1.jpg" && small.type == .jpeg)
    let properties = try properties(small)
    // Upright now, so it is the other way around.
    #expect(properties[kCGImagePropertyPixelWidth] as? Int == newWidth)
    #expect(properties[kCGImagePropertyPixelHeight] as? Int == newHeight)
    #expect(properties[kCGImagePropertyOrientation] as? Int ?? 1 == 1)
    #expect(properties[kCGImagePropertyGPSDictionary] == nil)
  }

  @Test(arguments: [UTType.png, .heic]) func whatWasTransparentBecomesWhite(type: UTType) async throws {
    let small = try await photo(type, width: 20, height: 20, isClear: true).shrunk(in: folder)
    let source = try #require(CGImageSourceCreateWithURL(small.url as CFURL, nil))
    let image = try #require(CGImageSourceCreateImageAtIndex(source, 0, nil))
    let data = try #require(image.dataProvider?.data as Data?)
    #expect(data.prefix(3).allSatisfy { $0 > 250 })
  }

  @Test func whatIsNoPhotoStaysAsItIs() async throws {
    let svg = try LocalFile.place(for: "a.svg", in: folder)
    try Data("<svg xmlns='http://www.w3.org/2000/svg'/>".utf8).write(to: svg)
    let photoshop = try #require(UTType("com.adobe.photoshop-image"))
    // iOS could read these as a picture.
    let places = try [svg, photo(.gif, width: 20, height: 20).url, photo(photoshop, width: 20, height: 20).url]
    for place in places {
      for type in [UTType.gif, .jpeg, .pdf] {
        let file = LocalFile(url: place, name: "a", type: type)
        #expect(try await file.shrunk(in: folder).url == file.url)
      }
    }
  }

  @Test func aPhotoByAnotherNameSaysNothingOfThePlaceEither() async throws {
    for type in [UTType.data, .pdf, .gif] {
      let original = try photo(.jpeg, width: 300, height: 200)
      let small = try await LocalFile(url: original.url, name: "a", type: type).shrunk(in: folder)
      #expect(small.type == .jpeg)
      #expect(try properties(small)[kCGImagePropertyGPSDictionary] == nil)
    }
  }

  @Test func aVideoBecomes720pAndSaysNothingOfThePlace() async throws {
    let original = try await video(width: 1920, height: 1080)
    #expect(try saysWhere(original))
    let small = try await original.shrunk(in: folder)
    #expect(small.name == "IMG_2.mp4" && small.type == .mpeg4Movie)
    let track = try #require(try await AVURLAsset(url: small.url).loadTracks(withMediaType: .video).first)
    #expect(try await track.load(.naturalSize) == CGSize(width: 1280, height: 720))
    #expect(try !saysWhere(small))
  }

  /// iOS stops the work when the app leaves the screen, and the video would otherwise be lost.
  @Test func whatWasInterruptedStartsAgain() async throws {
    var tries = 0
    try await LocalFile.againWhenInterrupted {
      tries += 1
      if tries == 1 { throw AVError(.operationInterrupted) }
    }
    #expect(tries == 2)
    await #expect(throws: AVError.self) {
      try await LocalFile.againWhenInterrupted { throw AVError(.decodeFailed) }
    }
  }

  @Test func aSmallVideoIsNotMadeLarger() async throws {
    let small = try await video(width: 640, height: 360).shrunk(in: folder)
    let track = try #require(try await AVURLAsset(url: small.url).loadTracks(withMediaType: .video).first)
    #expect(try await track.load(.naturalSize) == CGSize(width: 640, height: 360))
  }

  /// However the file puts it, the place itself is always written like this.
  private func saysWhere(_ file: LocalFile) throws -> Bool {
    try Data(contentsOf: file.url).range(of: Data("+52.37".utf8)) != nil
  }

  private func video(width: Int, height: Int) async throws -> LocalFile {
    let url = try LocalFile.place(for: "IMG_2.mov", in: folder)
    let writer = try AVAssetWriter(outputURL: url, fileType: .mov)
    writer.metadata = [AVMetadataIdentifier.quickTimeMetadataLocationISO6709, .quickTimeUserDataLocationISO6709].map {
      let place = AVMutableMetadataItem()
      place.identifier = $0
      place.dataType = kCMMetadataBaseDataType_UTF8 as String
      place.value = "+52.3700+004.8900/" as NSString
      return place
    }
    let input = AVAssetWriterInput(
      mediaType: .video,
      outputSettings: [
        AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: width, AVVideoHeightKey: height,
      ])
    let frames = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: nil)
    writer.add(input)
    #expect(writer.startWriting())
    writer.startSession(atSourceTime: .zero)
    for frame in 0..<3 {
      var buffer: CVPixelBuffer?
      CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_32BGRA, nil, &buffer)
      while !input.isReadyForMoreMediaData { try await Task.sleep(for: .milliseconds(5)) }
      #expect(frames.append(try #require(buffer), withPresentationTime: CMTime(value: Int64(frame), timescale: 30)))
    }
    input.markAsFinished()
    await writer.finishWriting()
    return LocalFile(url: url, name: "IMG_2.mov", type: .quickTimeMovie)
  }
}

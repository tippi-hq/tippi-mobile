import AVFoundation
import SwiftUI
import VisionKit

/// The square that shows the camera, or why it can't.
struct Viewfinder: View {
  let isPairing: Bool
  let onScan: (String) -> Void
  @Environment(\.openURL) private var openURL
  @Environment(\.scenePhase) private var scenePhase
  @State private var access = AVCaptureDevice.authorizationStatus(for: .video)

  var body: some View {
    ZStack {
      if isPairing {
        ProgressView { Text("Pairing…") }
      } else if !DataScannerViewController.isSupported {
        Text("This device has no camera that can scan. Enter the code instead.")
      } else {
        camera
      }
    }
    .font(.footnote)
    .foregroundStyle(.faint)
    .padding(isShowingCamera ? 0 : 24)
    .frame(width: 250)
    .frame(minHeight: 250)
    .background(.raised)
    .clipShape(.rect(cornerRadius: 20))
    .overlay { RoundedRectangle(cornerRadius: 20).strokeBorder(.line) }
    .overlay {
      Corners().stroke(.strong, style: StrokeStyle(lineWidth: 3)).padding(15.5)
        .accessibilityHidden(true)
    }
    // Access may have been changed in Settings in the meantime.
    .onChange(of: scenePhase) { access = AVCaptureDevice.authorizationStatus(for: .video) }
  }

  private var isShowingCamera: Bool {
    !isPairing && DataScannerViewController.isSupported && access == .authorized
  }

  @ViewBuilder private var camera: some View {
    switch access {
    case .authorized:
      Scanner(onScan: onScan)
        .accessibilityLabel("Camera view for scanning the QR code")
    case .notDetermined:
      Button {
        Task {
          _ = await AVCaptureDevice.requestAccess(for: .video)
          access = AVCaptureDevice.authorizationStatus(for: .video)
        }
      } label: {
        VStack(spacing: 8) {
          Image(systemName: "viewfinder").font(.title)
          Text("Scan the QR code")
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .contentShape(.rect)
      }
    default:
      VStack(spacing: 12) {
        Text("tippi isn't allowed to use the camera.")
        Button("Open Settings") {
          if let settings = URL(string: UIApplication.openSettingsURLString) { openURL(settings) }
        }
        .font(.subheadline.weight(.medium))
        .foregroundStyle(.strong)
      }
    }
  }
}

/// The camera, looking for QR codes.
private struct Scanner: UIViewControllerRepresentable {
  let onScan: (String) -> Void

  func makeUIViewController(context: Context) -> DataScannerViewController {
    let scanner = DataScannerViewController(
      recognizedDataTypes: [.barcode(symbologies: [.qr])], isGuidanceEnabled: false,
      isHighlightingEnabled: true)
    scanner.delegate = context.coordinator
    return scanner
  }

  func updateUIViewController(_ scanner: DataScannerViewController, context: Context) {
    context.coordinator.onScan = onScan
    // It throws while another app has the camera. The next update tries again.
    if !scanner.isScanning { try? scanner.startScanning() }
  }

  static func dismantleUIViewController(_ scanner: DataScannerViewController, coordinator: Coordinator) {
    scanner.stopScanning()
  }

  func makeCoordinator() -> Coordinator { Coordinator(onScan) }

  final class Coordinator: NSObject, DataScannerViewControllerDelegate {
    var onScan: (String) -> Void

    init(_ onScan: @escaping (String) -> Void) { self.onScan = onScan }

    func dataScanner(
      _ scanner: DataScannerViewController, didAdd added: [RecognizedItem],
      allItems: [RecognizedItem]
    ) {
      for case .barcode(let code) in added {
        if let text = code.payloadStringValue { return onScan(text) }
      }
    }
  }
}

/// The four corners around the camera view.
private struct Corners: Shape {
  func path(in square: CGRect) -> Path {
    let (length, radius) = (34.0, 12.0)
    var corner = Path()
    corner.move(to: CGPoint(x: 0, y: length))
    corner.addArc(
      tangent1End: .zero, tangent2End: CGPoint(x: length, y: 0), radius: radius)
    corner.addLine(to: CGPoint(x: length, y: 0))
    var all = Path()
    for turn in 0..<4 {
      all.addPath(
        corner,
        transform: CGAffineTransform(translationX: square.midX, y: square.midY)
          .rotated(by: Double(turn) * .pi / 2)
          .translatedBy(x: -square.width / 2, y: -square.height / 2))
    }
    return all
  }
}

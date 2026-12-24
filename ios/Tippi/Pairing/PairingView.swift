import SwiftUI

/// How to pair this phone with a computer or server: by camera, or by typing the code.
struct PairingView: View {
  let phone: Phone
  @State private var typed = ""
  /// Why the last thing typed or scanned wasn't even a code.
  @State private var notACode: String?
  @State private var lastScanned: String?
  @State private var failedAt: ContinuousClock.Instant?
  @ScaledMetric private var fieldHeight = 48.0

  var body: some View {
    ScrollView {
      VStack(spacing: 22) {
        Image(.logo)
          .foregroundStyle(.strong)
          .accessibilityLabel("tippi")
        VStack(spacing: 8) {
          Text("Pair with your Mac or server")
            .font(.title2.weight(.semibold))
            .foregroundStyle(.strong)
            .accessibilityAddTraits(.isHeader)
          Text(
            "On your Mac, open tippi, then Settings › General › Pair a phone. On a server, use the code the install script shows."
          )
          .font(.subheadline)
          .foregroundStyle(.bodyText)
        }
        Viewfinder(isPairing: isPairing, onScan: scanned)
        if let problem {
          Text(problem)
            .font(.subheadline)
            .foregroundStyle(.danger)
        }
        HStack(spacing: 12) {
          line
          Text("or enter the code").fixedSize()
          line
        }
        .font(.footnote)
        .foregroundStyle(.faint)
        HStack(spacing: 8) {
          field
          Button(action: submit) {
            Text("Pair")
              .font(.subheadline.weight(.medium))
              .padding(.horizontal, 20)
              .frame(minHeight: fieldHeight)
              .foregroundStyle(.onStrong)
              .background(.strong, in: .rect(cornerRadius: 12))
          }
          .disabled(isPairing || typed.isEmpty)
        }
        Text("Each code works once and expires after 5 minutes. No account needed.")
          .font(.footnote)
          .foregroundStyle(.faint)
      }
      .multilineTextAlignment(.center)
      .frame(maxWidth: .infinity)
      .padding(.horizontal, 24)
      .padding(.vertical, 40)
    }
    .scrollDismissesKeyboard(.interactively)
    .background(.panel)
    .onChange(of: phone.pairing) {
      // What happens with a real code is newer.
      if phone.pairing != .idle { notACode = nil }
      if case .failed = phone.pairing { failedAt = .now } else { failedAt = nil }
    }
    .onChange(of: problem) {
      if let problem { AccessibilityNotification.Announcement(problem).post() }
    }
  }

  private var line: some View {
    Rectangle().fill(.line).frame(height: 1)
  }

  private var field: some View {
    TextField("Pairing code", text: $typed)
      .font(.body.monospaced())
      .multilineTextAlignment(.leading)
      .textInputAutocapitalization(.characters)
      .autocorrectionDisabled()
      .keyboardType(.asciiCapable)
      .submitLabel(.go)
      .onSubmit(submit)
      .onChange(of: typed) { typed = TypedCode.whileTyping($1, after: $0) }
      .padding(.horizontal, 14)
      .frame(minHeight: fieldHeight)
      .overlay { RoundedRectangle(cornerRadius: 12).strokeBorder(.fieldLine) }
      .disabled(isPairing)
  }

  private var isPairing: Bool { phone.pairing == .underway }

  private var problem: String? {
    if let notACode { return notACode }
    guard case .failed(let error) = phone.pairing else { return nil }
    let scanInstead = " If you use your own relay, scan the QR code instead."
    return error.explanation + (phone.mayNeedToScan ? scanInstead : "")
  }

  private func submit() {
    notACode = nil
    switch PairingCode(typed) {
    case .typed(let code):
      typed = ""
      Task { await phone.pair(with: .typed(code)) }
    case .scanned(let code):
      typed = ""
      phone.ask(code)
    case nil:
      notACode = "That isn't a pairing code. It has 10 letters, like KQOMX-WITPB."
    }
  }

  private func scanned(_ text: String) {
    // The camera often still sees the code that just failed. Asking again would hide the reason.
    if text == lastScanned, let failedAt, .now - failedAt < .seconds(5) { return }
    lastScanned = text
    guard let code = ScannedCode(text) else {
      notACode = "That QR code isn't from tippi."
      return
    }
    notACode = nil
    phone.ask(code)
  }
}

extension LinkError {
  /// What to tell the user when pairing fails.
  fileprivate var explanation: String {
    switch self {
    case .codeUnknown, .notPaired:
      "That code has expired or was already used. Make a new one on your Mac or server."
    case .codeWrong:
      "That code wasn't right, and each one can be tried only once. Make a new one on your Mac or server."
    case .offline, .sessionLost:
      "Your Mac or server didn't answer. Check that tippi is open there, then make a new code."
    case .closed, .timeout, .signInFailed:
      "Can't connect right now. Check your internet connection, then make a new code."
    case .differentRelay:
      "That code is for another relay. This phone can only use the one its other machines are on."
    case .tooManyPeers:
      "This phone or that machine is paired with too many others. Unpair one first."
    case .tooManyFinds:
      "Too many codes tried. Wait a minute, then try again."
    case .storageFailed:
      "This phone couldn't save the pairing. Restart it, then try again."
    case .busy, .tooLarge, .refused:
      "Pairing didn't work. Make a new code and try again."
    }
  }
}

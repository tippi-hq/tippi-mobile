import SwiftUI

/// Asks before pairing with a code that the user didn't type, because a link can come from anyone.
struct PairingQuestion: ViewModifier {
  let phone: Phone
  /// Only what is on top can ask.
  var isOnTop = true

  func body(content: Content) -> some View {
    content.alert("Pair with this machine?", isPresented: .constant(code != nil), presenting: code) {
      _ in
      Button("Pair") { Task { await phone.answer(true) } }
      Button("Cancel", role: .cancel) { Task { await phone.answer(false) } }
    } message: { code in
      Text(
        "Only pair if you made this code yourself, on your own Mac or server. It connects through \(code.relay.host() ?? "")."
      )
    }
  }

  private var code: ScannedCode? {
    if isOnTop, case .asking(let code) = phone.pairing { code } else { nil }
  }
}

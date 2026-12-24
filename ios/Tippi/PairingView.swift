import SwiftUI

/// The first screen: how to pair this phone with a computer or server.
struct PairingView: View {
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
        .multilineTextAlignment(.center)
      }
      .frame(maxWidth: .infinity)
      .padding(.horizontal, 24)
      .padding(.top, 40)
    }
    .background(.panel)
  }
}

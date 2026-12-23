import SwiftUI

/// The machines this phone is paired with.
struct MachinesView: View {
  let phone: Phone
  @Binding var isAdding: Bool
  @State private var unpairing: Machine?
  @State private var couldNotSave = false

  var body: some View {
    NavigationStack {
      List(phone.machines.all) { machine in
        HStack {
          Text(machine.shownName).foregroundStyle(.strong)
          Spacer()
          Button("Unpair") { unpairing = machine }
            // Otherwise a tap anywhere in the row counts.
            .buttonStyle(.borderless)
            .foregroundStyle(.danger)
            .accessibilityLabel("Unpair \(machine.shownName)")
        }
      }
      .navigationTitle("Paired")
      .toolbar { Button("Pair another", systemImage: "plus") { isAdding = true } }
      .sheet(isPresented: $isAdding, onDismiss: phone.clearFailure) {
        PairingView(phone: phone).modifier(PairingQuestion(phone: phone))
      }
      .alert(
        "Unpair \(unpairing?.shownName ?? "")?", isPresented: .constant(unpairing != nil),
        presenting: unpairing
      ) { machine in
        Button("Unpair", role: .destructive) { unpair(machine) }
        Button("Cancel", role: .cancel) { unpairing = nil }
      } message: { _ in
        Text("To use it from this phone again, you need a new code.")
      }
      .alert("Couldn't unpair", isPresented: $couldNotSave) {
      } message: {
        Text("Restart your phone, then try again.")
      }
    }
  }

  private func unpair(_ machine: Machine) {
    unpairing = nil
    do { try phone.unpair(machine) } catch { couldNotSave = true }
  }
}

extension Machine {
  fileprivate var shownName: String { name ?? "Mac or server" }
}

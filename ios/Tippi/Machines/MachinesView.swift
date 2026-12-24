import SwiftUI

/// The machines this phone is paired with.
struct MachinesView: View {
  let phone: Phone
  /// The one whose web UI is open.
  let current: DeviceID?
  let onChoose: (Machine) -> Void
  let onPairAnother: () -> Void
  @Environment(\.dismiss) private var dismiss
  @State private var unpairing: Machine?
  @State private var couldNotSave = false

  var body: some View {
    NavigationStack {
      List(phone.machines.all) { machine in
        HStack {
          Button { onChoose(machine) } label: {
            HStack {
              Text(machine.shownName).foregroundStyle(.strong)
              if machine.id == current {
                Image(systemName: "checkmark").foregroundStyle(.faint).accessibilityLabel("Open now")
              }
              Spacer()
            }
            .contentShape(.rect)
          }
          Button("Unpair") { unpairing = machine }
            .foregroundStyle(.danger)
            .accessibilityLabel("Unpair \(machine.shownName)")
        }
        // Otherwise a tap anywhere in the row counts for both.
        .buttonStyle(.borderless)
      }
      .navigationTitle("Paired")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("Done") { dismiss() } }
        ToolbarItem { Button("Pair another", systemImage: "plus", action: onPairAnother) }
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
  var shownName: String { name ?? "Mac or server" }
}

import Foundation
import UserNotifications

/// What the notification extension does: one short connection to the relay, to ask the machines for news.
/// It is here so that the app's tests can reach it.
@MainActor
final class Visit: Asking {
  /// Two at once would close each other's connection, because a relay keeps one for each device.
  private static var last: Task<Void, Never>?

  private let machines: SavedMachines
  private let socket: any Socket
  private let isAppOnScreen: () -> Bool
  private let requests = Requests()
  private var connecting: Task<DeviceLink, any Error>?

  init(
    _ machines: SavedMachines, over socket: (any Socket)? = nil,
    isAppOnScreen: @escaping () -> Bool = { OnScreen.isSet }
  ) {
    self.machines = machines
    self.isAppOnScreen = isAppOnScreen
    self.socket = socket ?? SystemSocket(machines.relay, deviceID: machines.identity.deviceID)
  }

  /// Shows the news once the pushes before this one are dealt with.
  static func takeTurn(with push: PendingPush) async {
    let before = last
    let turn = Task {
      await before?.value
      // The app shows what there is by itself, over the connection that it has already.
      if !OnScreen.isSet, !Task.isCancelled, let machines = SavedMachines(Keychain(name: "machines")) {
        let visit = Visit(machines)
        await visit.showNews(as: push, on: UNUserNotificationCenter.current())
        visit.leave()
      }
      push.show()
    }
    last = turn
    await withTaskCancellationHandler { await turn.value } onCancel: { turn.cancel() }
  }

  /// The first notice takes the place of the push, unless iOS has already shown that. The others are added
  /// beside it.
  func showNews(as push: PendingPush, on board: any NoticeBoard) async {
    let paired = machines.all
    let all = await news(from: paired)
    let new = await board.update(with: all, isOnlyMachine: paired.count == 1)
    let isReplaced = new.first.map { push.use($0.content) } ?? false
    for notice in new.dropFirst(isReplaced ? 1 : 0) { await board.add(notice.content, id: notice.id) }
    await withTaskGroup { group in
      for (machine, news) in all {
        group.addTask {
          await self.setTold(shown: news.notices.map(\.id), withdrawn: news.withdrawn, to: machine.id)
        }
      }
    }
  }

  func ask(_ request: Request, of machine: DeviceID, onAnswer: @escaping Requests.OnAnswer) -> String {
    requests.ask(request, of: machine, over: { try await self.link() }, onAnswer: onAnswer)
  }

  func cancel(_ id: String) { _ = requests.cancel(id) }

  private func leave() {
    requests.lose()
    socket.close()
  }

  private func link() async throws -> DeviceLink {
    if let connecting { return try await connecting.value }
    // The relay would end the app's connection for this one.
    if isAppOnScreen() { throw LinkError.closed }
    let connecting = Task {
      try await DeviceLink.connect(
        to: machines.relay, as: machines.identity, secrets: machines,
        handlers: .init(
          onMessage: { [requests] machine, message, done in
            done()
            if let message = Message(message) { _ = requests.receive(message, from: machine) }
          },
          onUnpaired: { [requests] in requests.lose($0) },
          onClosed: { [requests] in requests.lose() }),
        over: socket)
    }
    self.connecting = connecting
    return try await connecting.value
  }
}

/// The one notification that a push becomes.
final class PendingPush: @unchecked Sendable {
  // Unchecked, because iOS calls from any thread. The lock guards all of it.
  private let lock = NSLock()
  private var handler: ((UNNotificationContent) -> Void)?
  private var content = UNNotificationContent.unnamed

  init(_ handler: @escaping (UNNotificationContent) -> Void) { self.handler = handler }

  /// Returns false if it comes too late.
  func use(_ content: UNNotificationContent) -> Bool {
    lock.withLock {
      if handler != nil { self.content = content }
      return handler != nil
    }
  }

  /// Only the first time counts: iOS ends the extension soon after.
  func show() {
    let (handler, content) = lock.withLock {
      defer { self.handler = nil }
      return (self.handler, self.content)
    }
    handler?(content)
  }
}

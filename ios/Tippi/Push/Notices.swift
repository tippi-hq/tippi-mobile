import Observation
import UIKit
import UserNotifications

/// Notifications, as far as the app itself is concerned: whether they are allowed, those that come while it
/// is on screen, and opening the chat of one that is tapped.
@MainActor
@Observable
final class Notices: NSObject {
  static let shared = Notices()

  enum Permission: String, Codable {
    case granted, denied, undetermined
  }

  /// A chat that a tapped notification is about, until it is opened.
  var wanted: NoticeOrigin?
  /// The chat on screen, which needs no notifications.
  @ObservationIgnored var visible: (machine: DeviceID, chat: String)? {
    didSet { if visible?.chat != oldValue?.chat { Task { await clearVisible() } } }
  }

  @ObservationIgnored private var phone: Phone?
  @ObservationIgnored private var wakeKeys: WakeKeys?
  @ObservationIgnored private var board: any NoticeBoard = UNUserNotificationCenter.current()
  @ObservationIgnored private var turn: Task<Void, Never>?

  func start(_ phone: Phone, wakeKeys: WakeKeys? = nil, board: (any NoticeBoard)? = nil) {
    self.phone = phone
    self.wakeKeys = wakeKeys ?? WakeKeys(phone)
    if let board { self.board = board }
  }

  // MARK: Permission

  func permission() async -> Permission {
    switch await board.allowed() {
    case .notDetermined: .undetermined
    case .denied: .denied
    default: .granted
    }
  }

  /// Has iOS ask the user, unless it has already.
  func request() async -> Permission {
    _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])
    // The page is waiting for the answer, and this can take a while.
    Task { await arrange() }
    return await permission()
  }

  func openSettings() {
    guard let url = URL(string: UIApplication.openNotificationSettingsURLString) else { return }
    UIApplication.shared.open(url)
  }

  // MARK: Being woken

  /// Brings everything up to date when the app comes on screen, or is paired with another machine.
  func arrange() async {
    await clearUnpaired()
    let permission = await permission()
    guard permission != .undetermined else { return }
    wakeKeys?.isAllowed = permission == .granted
    // Answers with the token, which is a new one now and then.
    if permission == .granted { UIApplication.shared.registerForRemoteNotifications() }
    await wakeKeys?.settle()
  }

  func use(token: Data) async {
    wakeKeys?.token = token.map { String(format: "%02x", $0) }.joined()
    await wakeKeys?.settle()
  }

  // MARK: What is shown

  /// The user is here now: takes back what is over, and what only said that there is news.
  func tidyUp() async {
    await inTurn { [self] in
      await clear { $0.about == nil }
      await clearVisible()
      guard let phone else { return }
      let all = await phone.news(from: phone.machines.all)
      _ = await board.update(with: all, isOnlyMachine: true)
      for (machine, news) in all { await phone.setTold(withdrawn: news.withdrawn, to: machine.id) }
    }
  }

  /// A push came while the app has the connection, so the extension has left it alone.
  func showNews() async {
    await inTurn { [self] in
      guard let phone else { return }
      let paired = phone.machines.all
      let all = await phone.news(from: paired)
      let new = await board.update(with: all, isOnlyMachine: paired.count == 1)
      for notice in new where !isVisible(notice.origin) {
        await board.add(notice.content, id: notice.id)
      }
      if new.isEmpty, all.count < paired.count { await board.add(.unnamed, id: "unnamed") }
      for (machine, news) in all {
        await phone.setTold(shown: news.notices.map(\.id), withdrawn: news.withdrawn, to: machine.id)
      }
    }
  }

  /// Two at once would both find that a notice isn't shown yet.
  private func inTurn(_ work: @escaping () async -> Void) async {
    let before = turn
    let task = Task {
      await before?.value
      await work()
    }
    turn = task
    await task.value
  }

  func isVisible(_ origin: NoticeOrigin) -> Bool {
    phone?.isOnScreen == true && visible?.machine == origin.machine
      && visible?.chat == origin.chat.sessionId
  }

  private func clearVisible() async { await clear { $0.about.map(isVisible) ?? false } }

  /// A machine that isn't paired any more can't take them back itself.
  private func clearUnpaired() async {
    guard let paired = phone?.machines.all.map(\.id) else { return }
    await clear { $0.about.map { !paired.contains($0.machine) } ?? false }
  }

  private func clear(_ isGone: (ShownNotice) -> Bool) async {
    let gone = await board.shown().filter(isGone)
    if !gone.isEmpty { board.remove(gone.map(\.id)) }
  }
}

// iOS calls these on the main thread. Were that to change, it would end the app rather than race.
extension Notices: @preconcurrency UNUserNotificationCenterDelegate {
  func userNotificationCenter(
    _ center: UNUserNotificationCenter, willPresent notification: UNNotification,
    withCompletionHandler present: @escaping (UNNotificationPresentationOptions) -> Void
  ) {
    let origin = NoticeOrigin(notification.request.content)
    // Not one that `showNews` has added itself.
    let isPush = origin == nil && notification.request.trigger is UNPushNotificationTrigger
    if isPush { Task { await showNews() } }
    present(isPush || origin.map(isVisible) ?? false ? [] : [.banner, .list, .sound])
  }

  func userNotificationCenter(
    _ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
    withCompletionHandler done: @escaping () -> Void
  ) {
    if response.actionIdentifier == UNNotificationDefaultActionIdentifier {
      wanted = NoticeOrigin(response.notification.request.content)
    }
    done()
  }
}

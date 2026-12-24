import UserNotifications

/// The notifications this app has on the phone.
@MainActor
protocol NoticeBoard {
  /// Whether the user allows any.
  func allowed() async -> UNAuthorizationStatus
  func shown() async -> [ShownNotice]
  func add(_ notice: UNNotificationContent, id: String) async
  func remove(_ ids: [String])
}

/// A notification as the phone shows it. A push has an ID of its own, so the notice it stands for is noted
/// beside it.
struct ShownNotice: Equatable {
  let id: String
  /// Nil for one that says only that there is news.
  let about: NoticeOrigin?
}

/// Which notice a notification shows, and what it opens.
struct NoticeOrigin: Equatable {
  let machine: DeviceID
  let notice: String
  let chat: ChatPlace

  init(machine: DeviceID, notice: String, chat: ChatPlace) {
    (self.machine, self.notice, self.chat) = (machine, notice, chat)
  }

  /// Nil if it isn't one that this app made.
  init?(_ content: UNNotificationContent) {
    let info = content.userInfo
    guard let machine = (info["machine"] as? String).flatMap(DeviceID.init),
      let notice = info["notice"] as? String, let session = info["session"] as? String,
      let chat = ChatPlace(sessionId: session, focusId: info["focus"] as? String)
    else { return nil }
    self.init(machine: machine, notice: notice, chat: chat)
  }

  var userInfo: [String: String] {
    var info = ["machine": machine.text, "notice": notice, "session": chat.sessionId]
    info["focus"] = chat.focusId
    return info
  }
}

extension UNNotificationContent {
  /// Says only that there is news. It is in the app, because a push could say anything if the relay were
  /// dishonest.
  static var unnamed: UNNotificationContent {
    let content = UNMutableNotificationContent()
    content.title = "tippi"
    content.body = "There’s news from one of your machines."
    return content
  }
}

extension UNUserNotificationCenter: NoticeBoard {
  func allowed() async -> UNAuthorizationStatus { await notificationSettings().authorizationStatus }

  func shown() async -> [ShownNotice] {
    await deliveredNotifications().map {
      ShownNotice(id: $0.request.identifier, about: NoticeOrigin($0.request.content))
    }
  }

  func add(_ notice: UNNotificationContent, id: String) async {
    // Not allowed by the user: then it isn't shown, as they wish.
    try? await add(UNNotificationRequest(identifier: id, content: notice, trigger: nil))
  }

  func remove(_ ids: [String]) { removeDeliveredNotifications(withIdentifiers: ids) }
}

/// A notice, ready to be shown.
struct ReadyNotice {
  let origin: NoticeOrigin
  let content: UNNotificationContent

  private static let longestTitle = 200
  private static let longestBody = 1000

  /// `isOnlyMachine` leaves out the machine's name, which then says nothing.
  init(_ notice: Notice, from machine: Machine, isOnlyMachine: Bool) {
    origin = NoticeOrigin(machine: machine.id, notice: notice.id, chat: notice.chat)
    let content = UNMutableNotificationContent()
    content.title = String(notice.title.prefix(Self.longestTitle))
    if !isOnlyMachine { content.subtitle = machine.name ?? "" }
    content.body = String(notice.body.prefix(Self.longestBody))
    content.sound = .default
    content.interruptionLevel = notice.urgency == "time-sensitive" ? .timeSensitive : .active
    content.threadIdentifier = "\(machine.id.text) \(notice.chat.sessionId)"
    content.userInfo = origin.userInfo
    self.content = content
  }

  /// The same whenever a machine repeats it, so that a repeated one takes the place of the first.
  var id: String { "\(origin.machine.text) \(origin.notice)" }
}

extension NoticeBoard {
  /// Takes back what is over. Returns the notices that aren't on the phone yet.
  func update(with all: [(machine: Machine, news: News)], isOnlyMachine: Bool) async -> [ReadyNotice] {
    let shown = await shown()
    let isOver = { (origin: NoticeOrigin) in
      all.contains { $0.machine.id == origin.machine && $0.news.withdrawn.contains(origin.notice) }
    }
    let over = shown.filter { $0.about.map(isOver) ?? false }
    if !over.isEmpty { remove(over.map(\.id)) }
    let kept = shown.compactMap(\.about).filter { !isOver($0) }
    return all.flatMap { machine, news in
      news.notices.map { ReadyNotice($0, from: machine, isOnlyMachine: isOnlyMachine) }
    }.filter { new in
      !kept.contains { $0.machine == new.origin.machine && $0.notice == new.origin.notice }
    }
  }
}

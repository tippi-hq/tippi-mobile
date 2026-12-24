import UserNotifications

/// Woken by a push, which says nothing: asks the machines what there is to tell, and shows that instead.
/// iOS runs this apart from the app, for at most 30 seconds.
final class NotificationService: UNNotificationServiceExtension {
  private var visit: Task<Void, Never>?
  private var pending: PendingPush?

  override func didReceive(
    _ request: UNNotificationRequest,
    withContentHandler show: @escaping (UNNotificationContent) -> Void
  ) {
    let pending = PendingPush(show)
    self.pending = pending
    visit = Task { @MainActor in await Visit.takeTurn(with: pending) }
  }

  override func serviceExtensionTimeWillExpire() {
    visit?.cancel()
    pending?.show()
  }
}

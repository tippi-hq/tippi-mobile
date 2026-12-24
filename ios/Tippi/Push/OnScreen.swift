import notify

/// Tells the notification extension whether the app is on screen, and so has the connection. The system
/// keeps this for as long as anyone is registered for it, so it goes when the app ends.
enum OnScreen {
  /// Only the app may hold on to this.
  private static let token: Int32? = register()

  static func set(_ isOnScreen: Bool) {
    if let token { notify_set_state(token, isOnScreen ? 1 : 0) }
  }

  /// Registers anew each time. Were the extension to stay registered, it would still read what an app said
  /// that has crashed since.
  static var isSet: Bool {
    guard let token = register() else { return false }
    defer { notify_cancel(token) }
    var state: UInt64 = 0
    return notify_get_state(token, &state) == NOTIFY_STATUS_OK && state == 1
  }

  private static func register() -> Int32? {
    var token: Int32 = 0
    let status = notify_register_check("dev.tippi.mobile.on-screen", &token)
    return status == NOTIFY_STATUS_OK ? token : nil
  }
}

import notify

/// Tells the notification extension whether the app is on screen, and so has the connection. The system
/// keeps this for as long as the app runs, so it can't be left behind by an app that was ended.
enum OnScreen {
  private static let token: Int32? = {
    var token: Int32 = 0
    let status = notify_register_check("dev.tippi.mobile.on-screen", &token)
    return status == NOTIFY_STATUS_OK ? token : nil
  }()

  static func set(_ isOnScreen: Bool) {
    if let token { notify_set_state(token, isOnScreen ? 1 : 0) }
  }

  static var isSet: Bool {
    var state: UInt64 = 0
    guard let token, notify_get_state(token, &state) == NOTIFY_STATUS_OK else { return false }
    return state == 1
  }
}

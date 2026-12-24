import Observation
import UIKit

/// "Paired machines" in the menu of the app's icon: a way to that list which no machine's page can block.
@MainActor
@Observable
final class IconMenu {
  static let shared = IconMenu()

  var wantsMachines = false

  fileprivate func choose(_ item: UIApplicationShortcutItem) { wantsMachines = item.type == "machines" }
}

/// SwiftUI has no way of its own to hear of the icon's menu.
final class AppDelegate: NSObject, UIApplicationDelegate {
  func application(
    _ application: UIApplication, configurationForConnecting session: UISceneSession,
    options: UIScene.ConnectionOptions
  ) -> UISceneConfiguration {
    if let item = options.shortcutItem { IconMenu.shared.choose(item) }
    let configuration = UISceneConfiguration(name: nil, sessionRole: session.role)
    configuration.delegateClass = SceneDelegate.self
    return configuration
  }
}

private final class SceneDelegate: NSObject, UIWindowSceneDelegate {
  func windowScene(
    _ scene: UIWindowScene, performActionFor item: UIApplicationShortcutItem
  ) async -> Bool {
    IconMenu.shared.choose(item)
    return true
  }
}

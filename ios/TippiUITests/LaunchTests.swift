import XCTest

final class LaunchTests: XCTestCase {
  @MainActor
  func testOpensOnPairing() {
    let app = XCUIApplication()
    app.launch()
    XCTAssertTrue(app.staticTexts["Pair with your Mac or server"].waitForExistence(timeout: 30))
  }
}

import XCTest

final class LaunchTests: XCTestCase {
  @MainActor
  func testOpensOnPairingAndAddsTheDash() {
    let app = XCUIApplication()
    app.launch()
    XCTAssertTrue(app.staticTexts["Pair with your Mac or server"].waitForExistence(timeout: 30))
    let field = app.textFields["Pairing code"]
    field.tap()
    field.typeText("kqomxw")
    XCTAssertEqual(field.value as? String, "KQOMX-W")
  }
}

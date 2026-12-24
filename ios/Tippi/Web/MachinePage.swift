import Observation
import WebKit

/// One machine's web UI, running in a web view. It reaches that machine and no other.
@MainActor
@Observable
final class MachinePage: NSObject {
  enum State: Equatable {
    case opening
    case open
    /// There is no copy yet, and the machine can't be reached.
    case unreachable
  }

  static let scheme = "tippi-app"
  private static let host = "app"
  static let address = URL(string: "\(scheme)://\(host)/")!  // A constant that is a valid address.
  private static let bridge = "tippiPhone"

  private(set) var state = State.opening
  @ObservationIgnored let view: WKWebView
  @ObservationIgnored var onMachines: () -> Void = {}
  /// Called with the ID of the chat on screen, or nil on any other of the page's screens.
  @ObservationIgnored var onChat: (String?) -> Void = { _ in }
  @ObservationIgnored let machine: DeviceID
  @ObservationIgnored private let phone: Phone
  @ObservationIgnored private let notices: Notices
  @ObservationIgnored private let saved: SavedUI
  @ObservationIgnored private var version: WebUI?
  @ObservationIgnored private var isUpdating = false
  /// Where the page opens.
  @ObservationIgnored private var start = MachinePage.address
  @ObservationIgnored private var addressWatch: NSKeyValueObservation?
  /// The page's own requests over the bridge: its IDs, and those on the link.
  @ObservationIgnored private var requests: [String: String] = [:]
  @ObservationIgnored private var loads: [ObjectIdentifier: Load] = [:]

  /// Something the web view loads by address: a file of the page, or an image from the machine.
  private struct Load {
    let task: any WKURLSchemeTask
    /// A new task can get the key of one that has gone.
    let id = UUID()
    var request: String?
  }

  init(_ machine: DeviceID, on phone: Phone, storage: WebStorage, notices: Notices = .shared) {
    self.machine = machine
    self.phone = phone
    self.notices = notices
    saved = SavedUI(in: storage.folder(for: machine)) { [weak phone] path in
      try await phone?.download(path, from: machine) ?? { throw LinkError.closed }()
    }
    let configuration = WKWebViewConfiguration()
    configuration.websiteDataStore = storage.websiteData(for: machine)
    configuration.allowsInlineMediaPlayback = true
    let handlers = WeakHandlers()
    configuration.setURLSchemeHandler(handlers, forURLScheme: Self.scheme)
    configuration.userContentController.add(handlers, name: Self.bridge)
    // The same shape as Android's own bridge object, so the page needs to know only one.
    configuration.userContentController.addUserScript(
      WKUserScript(
        source: """
          window.\(Self.bridge) = {
            onmessage: null,
            postMessage: (text) => window.webkit.messageHandlers.\(Self.bridge).postMessage(text),
          };
          """, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    view = WKWebView(frame: .zero, configuration: configuration)
    super.init()
    handlers.page = self
    view.navigationDelegate = self
    view.uiDelegate = self
    view.scrollView.contentInsetAdjustmentBehavior = .never
    view.scrollView.delegate = self
    // Each screen of the page is a step in its history, so the swipe goes back from one.
    view.allowsBackForwardNavigationGestures = true
    view.isOpaque = false
    addressWatch = view.observe(\.url) { [weak self] view, _ in
      MainActor.assumeIsolated {
        let path = view.url?.pathComponents ?? []
        self?.onChat(path.count == 3 && path[1] == "chat" ? path[2] : nil)
      }
    }
    #if DEBUG
      view.isInspectable = true
    #endif
  }

  /// Opens the page, from the saved copy if there is one. Then looks for a newer version.
  func open() async {
    state = .opening
    do {
      version = try await saved.open()
    } catch {
      state = .unreachable
      return
    }
    view.load(URLRequest(url: start))
    start = Self.address
    state = .open
    await update()
  }

  /// Shows a chat, now or as soon as the page opens. It only goes there, as following a link would.
  func show(_ chat: ChatPlace) {
    guard let address = URL(string: chat.path, relativeTo: Self.address)?.absoluteURL else { return }
    if state == .open { view.load(URLRequest(url: address)) } else { start = address }
  }

  /// Tries again, or looks for a newer version, when the app is back on screen.
  func refresh() async {
    switch state {
    case .opening: break
    case .open: await update()
    case .unreachable: await open()
    }
  }

  private func update() async {
    guard !isUpdating else { return }
    isUpdating = true
    // The relay carries only so many messages a second, and the page needs its own files first.
    while view.isLoading, (try? await Task.sleep(for: .milliseconds(100))) != nil {}
    // Without the machine, the copy does until the next time.
    try? await saved.update()
    isUpdating = false
  }

  /// Ends whatever the page still waits for.
  func forgetRequests() {
    for id in requests.values { phone.cancel(id) }
    requests = [:]
  }

  // MARK: The bridge

  fileprivate func receive(_ message: WKScriptMessage) {
    // A frame can post messages too, and may be a page that an agent wrote.
    let origin = message.frameInfo.securityOrigin
    guard message.frameInfo.isMainFrame, origin.protocol == Self.scheme, origin.host == Self.host,
      let text = message.body as? String
    else { return }
    receive(text)
  }

  func receive(_ text: String) {
    switch PageMessage(text) {
    case .request(let id, let request):
      guard requests[id] == nil else { return }
      requests[id] = phone.ask(request, of: machine) { [weak self] answer in
        guard let self else { return }
        if answer == .ended || answer == .lost { requests[id] = nil }
        tell(PageAnswer(answer, to: id))
      }
    case .cancel(let id):
      if let request = requests.removeValue(forKey: id) { phone.cancel(request) }
    case .refused(let id, let status): tell(PageAnswer(refusing: id, status: status))
    case .machines: onMachines()
    case .notifications(let id, let ask): Task { await answer(ask, id: id) }
    case nil: break
    }
  }

  private func answer(_ ask: PageMessage.AboutNotifications, id: String) async {
    if ask == .settings { notices.openSettings() }
    let permission = await ask == .request ? notices.request() : notices.permission()
    tell(NotificationsAnswer(id: id, ask: ask, permission: permission))
  }

  private func tell(_ answer: some Encodable) {
    guard let data = try? JSONEncoder().encode(answer) else { return }
    view.callAsyncJavaScript(
      "window.\(Self.bridge).onmessage?.({ data })",
      arguments: ["data": String(decoding: data, as: UTF8.self)], in: nil, in: .page)
  }

  // MARK: Loading by address

  fileprivate func start(_ task: any WKURLSchemeTask) {
    guard let url = task.request.url, url.host() == Self.host, task.request.httpMethod == "GET"
    else { return task.didFailWithError(URLError(.unsupportedURL)) }
    let key = ObjectIdentifier(task)
    let load = Load(task: task)
    loads[key] = load
    if url.path().hasPrefix("/v1/") {
      self.load(url, key)
    } else {
      Task { await loadFile(url.path(percentEncoded: false), url, key, load.id) }
    }
  }

  fileprivate func stop(_ task: any WKURLSchemeTask) {
    // Nothing may be said to a task after this, or WebKit ends the app.
    if let request = loads.removeValue(forKey: ObjectIdentifier(task))?.request {
      phone.cancel(request)
    }
  }

  private func loadFile(_ path: String, _ url: URL, _ key: ObjectIdentifier, _ id: UUID) async {
    guard let version, let file = version.file(at: path) else { return respond(url, key, 404) }
    let content = try? await saved.content(of: file)
    guard loads[key]?.id == id else { return }
    guard let content else {
      loads.removeValue(forKey: key)?.task.didFailWithError(URLError(.notConnectedToInternet))
      // Nothing in the app leads away from a page that is empty, or that lacks a part.
      if view.isLoading { state = .unreachable }
      return
    }
    let headers = [
      "content-type": file.type, "content-security-policy": version.policy,
      "x-content-type-options": "nosniff", "cache-control": "no-store",
      // Websites that a page takes images from needn't know where it is.
      "referrer-policy": "no-referrer",
    ]
    respond(url, key, 200, headers, content)
  }

  private func respond(
    _ url: URL, _ key: ObjectIdentifier, _ status: Int, _ headers: [String: String] = [:],
    _ content: Data = Data()
  ) {
    guard let task = loads.removeValue(forKey: key)?.task,
      let response = HTTPURLResponse(
        url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers)
    else { return }
    task.didReceive(response)
    task.didReceive(content)
    task.didFinish()
  }

  /// Images and other files that agents made, as they come from the machine.
  private func load(_ url: URL, _ key: ObjectIdentifier) {
    let query = url.query().map { "?\($0)" } ?? ""
    var request = Request(path: url.path() + query)
    request.headers["range"] = loads[key]?.task.request.value(forHTTPHeaderField: "Range")
    loads[key]?.request = phone.ask(request, of: machine) { [weak self] answer in
      guard let self, let task = loads[key]?.task else { return }
      switch answer {
      case .started(let status, let headers):
        guard
          let response = HTTPURLResponse(
            url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers)
        else { return }
        task.didReceive(response)
      case .content(let content): task.didReceive(Data(content))
      case .ended:
        loads[key] = nil
        task.didFinish()
      case .lost:
        loads[key] = nil
        task.didFailWithError(URLError(.networkConnectionLost))
      }
    }
  }
}

extension MachinePage: WKNavigationDelegate, WKUIDelegate {
  func webView(
    _ webView: WKWebView, decidePolicyFor action: WKNavigationAction
  ) async -> WKNavigationActionPolicy {
    guard let url = action.request.url else { return .cancel }
    let isPage = url.scheme == Self.scheme && url.host() == Self.host
    guard action.targetFrame?.isMainFrame ?? true else {
      // Frames show previews, and never a website.
      return isPage || ["about", "blob", "data"].contains(url.scheme) ? .allow : .cancel
    }
    if isPage {
      // A link to anything else would leave an error where the page was.
      return version?.file(at: url.path(percentEncoded: false)) == nil || url.path().hasPrefix("/v1/")
        ? .cancel : .allow
    }
    // The page's links open in the browser. A frame can't follow one here.
    if action.navigationType == .linkActivated { openOutside(url) }
    return .cancel
  }

  func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
    forgetRequests()
  }

  func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { webView.reload() }

  func webView(
    _ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
    for action: WKNavigationAction, windowFeatures: WKWindowFeatures
  ) -> WKWebView? {
    // Frames have no business opening anything.
    if action.sourceFrame.isMainFrame, let url = action.request.url { openOutside(url) }
    return nil
  }

  private func openOutside(_ url: URL) {
    guard ["https", "http", "mailto"].contains(url.scheme) else { return }
    UIApplication.shared.open(url)
  }
}

extension MachinePage: UIScrollViewDelegate {
  /// The page scrolls inside itself, and the view makes room for the keyboard. WebKit scrolls the whole
  /// page for it as well, and then takes taps in the wrong place.
  func scrollViewDidScroll(_ scrollView: UIScrollView) {
    if scrollView.contentOffset != .zero { scrollView.contentOffset = .zero }
  }
}

/// WebKit keeps its handlers as long as the web view, which the page owns: without this, neither would go.
@MainActor
private final class WeakHandlers: NSObject, WKURLSchemeHandler, WKScriptMessageHandler {
  weak var page: MachinePage?

  func webView(_ webView: WKWebView, start task: any WKURLSchemeTask) { page?.start(task) }
  func webView(_ webView: WKWebView, stop task: any WKURLSchemeTask) { page?.stop(task) }

  func userContentController(
    _ controller: WKUserContentController, didReceive message: WKScriptMessage
  ) { page?.receive(message) }
}

import WebKit

/// What the web view loads by address: the page's own files, what the user picked for it, and images from the
/// machine.
@MainActor
final class PageLoads: NSObject, WKURLSchemeHandler {
  private struct Load {
    let task: any WKURLSchemeTask
    /// A new task can get the key of one that has gone.
    let id = UUID()
    var request: String?
  }

  /// The version of the web UI that is open.
  var version: WebUI?
  /// Called when a file of the page is neither here nor to be had.
  var onMissingPart: () -> Void = {}
  private let machine: DeviceID
  private weak var phone: Phone?
  private let saved: SavedUI
  private let picked: PickedFiles
  private var loads: [ObjectIdentifier: Load] = [:]

  init(from machine: DeviceID, on phone: Phone, saved: SavedUI, picked: PickedFiles) {
    self.machine = machine
    self.phone = phone
    self.saved = saved
    self.picked = picked
  }

  func webView(_ webView: WKWebView, start task: any WKURLSchemeTask) {
    guard let url = task.request.url, url.host() == MachinePage.host, task.request.httpMethod == "GET"
    else { return task.didFailWithError(URLError(.unsupportedURL)) }
    let key = ObjectIdentifier(task)
    let load = Load(task: task)
    loads[key] = load
    if url.path().hasPrefix("/v1/") {
      self.load(url, key)
    } else if url.path().hasPrefix(PickedFiles.path) {
      loadPicked(url, key)
    } else {
      Task { await loadFile(url.path(percentEncoded: false), url, key, load.id) }
    }
  }

  func webView(_ webView: WKWebView, stop task: any WKURLSchemeTask) {
    // Nothing may be said to a task after this, or WebKit ends the app.
    if let request = loads.removeValue(forKey: ObjectIdentifier(task))?.request {
      phone?.cancel(request)
    }
  }

  private func loadFile(_ path: String, _ url: URL, _ key: ObjectIdentifier, _ id: UUID) async {
    guard let version, let file = version.file(at: path) else { return respond(url, key, 404) }
    let content = try? await saved.content(of: file)
    guard loads[key]?.id == id else { return }
    guard let content else {
      loads.removeValue(forKey: key)?.task.didFailWithError(URLError(.notConnectedToInternet))
      return onMissingPart()
    }
    let headers = [
      "content-type": file.type, "content-security-policy": version.policy,
      "x-content-type-options": "nosniff", "cache-control": "no-store",
      // Websites that a page takes images from needn't know where it is.
      "referrer-policy": "no-referrer",
    ]
    respond(url, key, 200, headers, content)
  }

  private func loadPicked(_ url: URL, _ key: ObjectIdentifier) {
    guard let content = picked.take(url.path()) else { return respond(url, key, 404) }
    // Whatever it is, it must never run as part of the page. The page knows its type already.
    let headers = [
      "content-type": "application/octet-stream", "x-content-type-options": "nosniff",
      "cache-control": "no-store",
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
    loads[key]?.request = phone?.ask(request, of: machine) { [weak self] answer in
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

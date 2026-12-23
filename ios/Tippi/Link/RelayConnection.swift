import Foundation

/// The WebSocket underneath a relay connection.
@MainActor
protocol Socket: AnyObject {
  func send(_ text: String)
  /// Returns the next message. Throws once the socket is closed.
  func receive() async throws -> String
  func close()
}

/// One signed-in connection to the relay. It doesn't reconnect: the app opens a new one.
@MainActor
final class RelayConnection {
  /// Something the relay says without being asked.
  enum Event {
    case message(from: DeviceID, payload: Bytes)
    case unpaired(DeviceID)
  }

  struct Handlers {
    let onEvent: @MainActor (Event) -> Void
    let onClosed: @MainActor () -> Void
  }

  /// Well under the relay's limit, because a slow network can hold messages back and then deliver them
  /// all at once.
  private static let pace = (burst: 100.0, perSecond: 40.0)
  private static let answerLimit = Duration.seconds(15)
  /// More than an honest relay ever causes. Each stray message is answered, so it could fill the memory.
  private static let queueLimit = 1000
  private static let pingInterval = Duration.seconds(30)

  private let socket: any Socket
  private let handlers: Handlers
  private(set) var isClosed = false
  private var nextID = 0
  /// Requests waiting for the relay's answer. Only `find` is answered with a device.
  private var waiting: [Int: Pending<DeviceID?>] = [:]
  private var queue: [(id: Int, text: String)] = []
  // The sign-in message has already used one.
  private var allowance = pace.burst - 1
  private var allowanceSetAt = ContinuousClock.now
  private var flushing: Task<Void, Never>?
  private var pinging: Task<Void, Never>?
  private var heardPong = true

  private init(_ socket: any Socket, _ handlers: Handlers) {
    self.socket = socket
    self.handlers = handlers
  }

  /// Signs in over a new socket, which proves which device this is.
  static func open(
    _ relay: RelayAddress, as identity: Identity, over socket: any Socket, handlers: Handlers
  ) async throws -> RelayConnection {
    var timedOut = false
    let timer = Task {
      try await Task.sleep(for: answerLimit)
      timedOut = true
      socket.close()
    }
    defer { timer.cancel() }
    do {
      let challenge = RelayFrame(try await socket.receive())
      guard challenge?.type == "challenge",
        let nonce = challenge?.nonce.flatMap(Bytes.init(base64URL:)), nonce.count == 32
      else { throw LinkError.signInFailed }
      var answer = RelayFrame(type: "auth")
      answer.publicKey = identity.publicKey.base64URL
      answer.signature = identity.signIn(host: relay.host, nonce: nonce).base64URL
      socket.send(try answer.encoded())
      guard RelayFrame(try await socket.receive())?.type == "ready" else {
        throw LinkError.signInFailed
      }
    } catch {
      socket.close()
      throw timedOut ? LinkError.timeout : LinkError.signInFailed
    }
    let connection = RelayConnection(socket, handlers)
    connection.start()
    return connection
  }

  /// Sends a request. Requests go out in the order they are made.
  func request(
    _ request: RelayFrame.Request, _ completion: @escaping Pending<DeviceID?>.Completion
  ) {
    let id = nextID
    nextID += 1
    guard !isClosed, let text = try? RelayFrame(request, id: id).encoded() else {
      return completion(.failure(.closed))
    }
    guard queue.count < Self.queueLimit else { return completion(.failure(.busy)) }
    waiting[id] = Pending { [weak self] result in
      self?.waiting[id] = nil
      completion(result)
    }
    queue.append((id, text))
    flush()
  }

  func close() {
    guard !isClosed else { return }
    isClosed = true
    socket.close()
    pinging?.cancel()
    flushing?.cancel()
    queue = []
    for pending in waiting.values { pending.end(.failure(.closed)) }
    handlers.onClosed()
  }

  private func start() {
    Task { [socket] in
      while let text = try? await socket.receive() { receive(text) }
      close()
    }
    pinging = Task { [weak self] in
      while true {
        try? await Task.sleep(for: Self.pingInterval)
        guard !Task.isCancelled, let self else { return }
        guard heardPong else { return close() }
        heardPong = false
        socket.send("ping")
      }
    }
  }

  private func receive(_ text: String) {
    guard !isClosed else { return }
    if text == "pong" {
      heardPong = true
      return
    }
    // Anything else means the relay is broken or hostile, so nothing it says can be relied on.
    guard let frame = RelayFrame(text), handle(frame) else { return close() }
  }

  /// Returns false if the frame isn't one that a relay sends.
  private func handle(_ frame: RelayFrame) -> Bool {
    switch frame.type {
    case "ok":
      guard let id = frame.id else { return false }
      waiting[id]?.end(.success(nil))
    case "found":
      guard let id = frame.id, let host = frame.host.flatMap(DeviceID.init) else { return false }
      waiting[id]?.end(.success(host))
    case "error":
      guard let id = frame.id, let code = frame.code else { return false }
      waiting[id]?.end(.failure(LinkError(relayCode: code)))
    case "message":
      guard let from = frame.from.flatMap(DeviceID.init),
        let payload = frame.payload.flatMap(Bytes.init(base64URL:))
      else { return false }
      handlers.onEvent(.message(from: from, payload: payload))
    case "unpaired":
      guard let peer = frame.peer.flatMap(DeviceID.init) else { return false }
      handlers.onEvent(.unpaired(peer))
    case "joined":
      // Someone used this device's code. This phone never shows one, so there is nothing to do.
      break
    default:
      return false
    }
    return true
  }

  /// Sends what is queued, no faster than the relay allows.
  private func flush() {
    guard flushing == nil else { return }
    let now = ContinuousClock.now
    let earned = (now - allowanceSetAt) / .seconds(1) * Self.pace.perSecond
    allowance = min(Self.pace.burst, allowance + earned)
    allowanceSetAt = now
    while allowance >= 1, !queue.isEmpty {
      let next = queue.removeFirst()
      allowance -= 1
      socket.send(next.text)
      // Counted from here, so waiting for a turn doesn't use up the relay's time to answer.
      waiting[next.id]?.expire(after: Self.answerLimit)
    }
    guard !queue.isEmpty else { return }
    flushing = Task { [weak self] in
      try? await Task.sleep(for: .milliseconds(25))
      guard !Task.isCancelled, let self else { return }
      flushing = nil
      flush()
    }
  }
}

/// A WebSocket from the system.
@MainActor
final class SystemSocket: Socket {
  private let task: URLSessionWebSocketTask

  /// The device ID goes beside the subprotocol, because proxies log addresses.
  init(_ relay: RelayAddress, deviceID: DeviceID) {
    // Ephemeral, so nothing about the relay is written to the phone.
    let session = URLSession(configuration: .ephemeral)
    task = session.webSocketTask(
      with: relay.connectURL, protocols: ["tippi-relay.v1", deviceID.text])
    task.resume()
    session.finishTasksAndInvalidate()
  }

  func send(_ text: String) {
    // A failure closes the socket, and `receive` then says so.
    task.send(.string(text)) { _ in }
  }

  func receive() async throws -> String {
    guard case .string(let text) = try await task.receive() else { throw LinkError.closed }
    return text
  }

  func close() {
    task.cancel(with: .normalClosure, reason: nil)
  }
}

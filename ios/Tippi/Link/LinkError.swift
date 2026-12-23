/// Why something couldn't be done.
enum LinkError: Error {
  case offline, notPaired, codeUnknown, tooManyPeers, tooManyFinds
  case closed, timeout, sessionLost, tooLarge, signInFailed
  /// The typed code led to a device, but its secret half was wrong. The code is used up.
  case codeWrong
  case differentRelay
  /// Another pairing is still under way.
  case busy
  case storageFailed
  /// The relay refused for a reason this app doesn't know.
  case refused

  /// Reads the relay's code for what went wrong.
  init(relayCode: String) {
    switch relayCode {
    case "offline": self = .offline
    case "not_paired": self = .notPaired
    case "invite_invalid": self = .codeUnknown
    case "too_many_peers": self = .tooManyPeers
    case "too_many_finds": self = .tooManyFinds
    default: self = .refused
    }
  }
}

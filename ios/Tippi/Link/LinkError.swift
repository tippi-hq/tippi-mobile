/// Why something couldn't be done. The first ones are the relay's own codes.
enum LinkError: String, Error {
  case offline
  case notPaired = "not_paired"
  case codeUnknown = "invite_invalid"
  case tooManyPeers = "too_many_peers"
  case tooManyFinds = "too_many_finds"

  case closed, timeout, sessionLost, tooLarge, signInFailed
  /// The typed code led to a device, but its secret half was wrong. The code is used up.
  case codeWrong
  case differentRelay
  /// Another pairing is still under way.
  case busy
  case storageFailed
  /// The relay refused for a reason this app doesn't know.
  case refused
}

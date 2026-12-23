package dev.tippi.mobile.link

/** Why something couldn't be done. Those with a code are the relay's own. */
enum class LinkError(val code: String? = null) {
    Offline("offline"),
    NotPaired("not_paired"),
    CodeUnknown("invite_invalid"),
    TooManyPeers("too_many_peers"),
    TooManyFinds("too_many_finds"),
    Closed,
    Timeout,
    SessionLost,
    TooLarge,
    SignInFailed,

    /** The typed code led to a device, but its secret half was wrong. The code is used up. */
    CodeWrong,
    DifferentRelay,

    /** Another pairing is still under way. */
    Busy,
    StorageFailed,

    /** The relay refused for a reason this app doesn't know. */
    Refused,
}

class LinkException(val error: LinkError) : Exception(error.name)

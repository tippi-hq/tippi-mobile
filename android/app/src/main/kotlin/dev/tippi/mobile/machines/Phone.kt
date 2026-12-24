package dev.tippi.mobile.machines

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.DeviceLink
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.PairingCode
import dev.tippi.mobile.link.RelayAddress
import dev.tippi.mobile.link.ScannedCode
import dev.tippi.mobile.link.Socket
import dev.tippi.mobile.link.SystemSocket
import dev.tippi.mobile.link.TypedCode
import dev.tippi.mobile.link.now
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** This phone among its machines: pairs with them, and stays connected while the app is open. */
class Phone(
    private val scope: CoroutineScope,
    val machines: Machines,
    private val name: String,
    private val makeSocket: (RelayAddress, DeviceID) -> Socket = ::SystemSocket,
) {
    sealed interface Pairing {
        data object Idle : Pairing

        /** The code came from outside the app or from the camera, so the user is asked first. */
        data class Asking(val code: ScannedCode) : Pairing
        data object Underway : Pairing
        data class Failed(val error: LinkError) : Pairing
    }

    var pairing by mutableStateOf<Pairing>(Pairing.Idle)
        private set

    /** Whether a typed code may have failed because it is on a relay that only its QR code can name. */
    var mayNeedToScan by mutableStateOf(false)
        private set

    /** Whether the app is on screen. The link is closed the rest of the time, to spare the battery. */
    var isOnScreen = false
        set(value) {
            if (field == value) return
            field = value
            // The network may well be back, and someone is waiting now.
            pause = SHORTEST_PAUSE
            if (value) settle() else if (visits == 0) disconnect()
        }

    /** How many are using the link for a moment while the app isn't on screen. */
    private var visits = 0

    /** One try at being connected, from opening to closing. Only the newest one counts. */
    private class Attempt(val relay: RelayAddress, val socket: Socket) {
        val startedAt = now()
        lateinit var opening: Deferred<DeviceLink>
        var link: DeviceLink? = null
    }

    private val requests = Requests(scope)
    private var attempt: Attempt? = null
    private var retrying: Job? = null

    /** How long to wait before the next try. It grows while connections fail or don't last. */
    private var pause = SHORTEST_PAUSE

    // Pairing

    /** Takes a code from a link or the camera. It only asks: nothing happens until the user agrees. */
    fun ask(code: ScannedCode) = when (pairing) {
        Pairing.Idle, is Pairing.Failed -> pairing = Pairing.Asking(code)
        // A second code must not take the place of the one the user is looking at.
        is Pairing.Asking, Pairing.Underway -> Unit
    }

    /** The user's answer to the code they were asked about. */
    fun answer(agreed: Boolean) {
        val asked = pairing as? Pairing.Asking ?: return
        pairing = Pairing.Idle
        if (agreed) pair(asked.code)
    }

    fun pair(code: PairingCode) {
        if (pairing == Pairing.Underway) return
        pairing = Pairing.Underway
        mayNeedToScan = false
        scope.launch {
            pairing = try {
                connection(relay(code)).pair(code)
                Pairing.Idle
            } catch (failure: LinkException) {
                // The relay counts tries for each connection, so the next one needs a new one.
                if (failure.error == LinkError.TooManyFinds) disconnect()
                mayNeedToScan = code is TypedCode && machines.all.isEmpty() && failure.error in listOf(
                    LinkError.CodeUnknown, LinkError.Closed, LinkError.Timeout, LinkError.SignInFailed)
                Pairing.Failed(failure.error)
            }
            settle()
        }
    }

    /** Forgets why the last pairing failed, once the user has moved on. */
    fun clearFailure() {
        if (pairing is Pairing.Failed) pairing = Pairing.Idle
    }

    /** Ends a pairing. The machine is told now, or else the next time the phone connects. */
    fun unpair(machine: Machine) {
        machines.leave(machine.id)
        requests.lose(machine.id)
        settle()
    }

    private fun relay(code: PairingCode): RelayAddress {
        val current = machines.relay.takeIf { machines.all.isNotEmpty() }
        return when (code) {
            is ScannedCode -> {
                if (current != null && current != code.relay) throw LinkException(LinkError.DifferentRelay)
                code.relay
            }
            is TypedCode -> current ?: TIPPI_RELAY ?: throw LinkException(LinkError.Refused)
        }
    }

    // Requests

    /** Asks a paired machine for something. Returns an ID to cancel it with. */
    fun ask(request: Request, machine: DeviceID, onAnswer: (Answer) -> Unit): String =
        requests.ask(request, machine, ::link, onAnswer)

    /** Gives up on a request, and tells the machine to stop working on it. */
    fun cancel(id: String) {
        requests.cancel(id)?.let { stop(id, it) }
    }

    /** Lets [work] use the link even if the app isn't on screen, which is so when a push arrives. */
    suspend fun visit(work: suspend () -> Unit) {
        visits += 1
        try {
            work()
        } finally {
            visits -= 1
            if (visits == 0 && !isOnScreen) disconnect()
        }
    }

    private suspend fun link() = connection(machines.relay ?: throw LinkException(LinkError.Closed))

    private fun stop(id: String, machine: DeviceID) {
        val link = attempt?.link ?: return
        scope.launch {
            try {
                link.send(Message.Cancel(id).encoded(), machine)
            } catch (_: LinkException) {
                // The machine finds out by itself that nobody is listening.
            }
        }
    }

    // The connection

    private val isNeeded get() = machines.all.isNotEmpty() || machines.leaving.isNotEmpty()

    /**
     * Gets to the connection this phone should have, after anything that may have changed that. A pairing
     * under way has the connection to itself until it is over.
     */
    private fun settle() {
        if (pairing == Pairing.Underway) return
        if (!isNeeded || attempt?.relay != machines.relay) disconnect()
        val link = attempt?.link
        if (link != null) catchUp(link) else connect(after = Duration.ZERO)
    }

    private fun connect(after: Duration) {
        retrying?.cancel()
        retrying = scope.launch {
            delay(after)
            val relay = machines.relay
            if (attempt != null || pairing == Pairing.Underway || !isNeeded || relay == null) return@launch
            try {
                connection(relay)
            } catch (_: LinkException) {
                // `ended` tries again.
            }
        }
    }

    /** Returns the connection to this relay, and opens it first if need be. */
    private suspend fun connection(relay: RelayAddress): DeviceLink {
        if (!isOnScreen && visits == 0) throw LinkException(LinkError.Closed)
        attempt?.let {
            if (it.relay == relay) return it.opening.await()
            disconnect()
        }
        val new = Attempt(relay, makeSocket(relay, machines.identity.deviceID))
        attempt = new
        // It finishes even if whoever started it is cancelled, so no open connection is ever lost. It is
        // lazy, so that it can't be done before it is noted here.
        new.opening = scope.async(start = CoroutineStart.LAZY) { open(new) }
        return new.opening.await()
    }

    private suspend fun open(new: Attempt): DeviceLink {
        try {
            val link = DeviceLink.connect(
                scope, new.relay, machines.identity, machines, Handlers(new), new.socket)
            // It may have ended already, or something newer may count now.
            if (attempt !== new || !link.isOpen) {
                link.close()
                throw LinkException(LinkError.Closed)
            }
            new.link = link
            catchUp(link)
            return link
        } catch (failure: LinkException) {
            ended(new)
            throw failure
        }
    }

    private inner class Handlers(private val attempt: Attempt) : DeviceLink.Handlers {
        override fun onMessage(from: DeviceID, message: ByteArray, done: () -> Unit) =
            receive(message, from, done)

        override fun onUnpaired(peer: DeviceID) {
            requests.lose(peer)
            disconnectIfUnneeded()
        }

        override fun onClosed() = ended(attempt)
    }

    private fun disconnect() {
        retrying?.cancel()
        val old = attempt
        // Cleared first, so that closing it doesn't count as something to recover from.
        attempt = null
        // Without one, those who ask are the ones waiting for the next.
        if (old != null) requests.lose()
        old?.link?.close()
        // Without a link it is still signing in. The relay would end this phone's newer connection for it.
        old?.socket?.close()
    }

    private fun disconnectIfUnneeded() {
        if (!isNeeded && pairing != Pairing.Underway) disconnect()
    }

    private fun ended(old: Attempt) {
        if (attempt !== old) return
        attempt = null
        requests.lose()
        val hasLasted = now() - old.startedAt > LONGEST_PAUSE
        pause = if (hasLasted) SHORTEST_PAUSE else (pause * 2).coerceAtMost(LONGEST_PAUSE)
        connect(after = pause)
    }

    // Messages

    /** Does what had to wait for a connection: tells the machines that were unpaired, and greets the rest. */
    private fun catchUp(link: DeviceLink) {
        if (pairing == Pairing.Underway) return
        for (machine in machines.all) scope.launch { greet(machine, link) }
        scope.launch {
            for (machine in machines.leaving) {
                // Looked at again each time, because it may have been paired anew in the meantime.
                if (pairing == Pairing.Underway) return@launch
                if (machine !in machines.leaving) continue
                try {
                    link.unpair(machine)
                    machines.setLeft(machine)
                } catch (_: LinkException) {
                    // It stays on the list, and the next connection tries again.
                    if (!link.isOpen) return@launch
                }
            }
            disconnectIfUnneeded()
        }
    }

    /** Says this phone's name. That also finds out whether the machine is still paired. */
    private suspend fun greet(machine: Machine, link: DeviceLink) {
        try {
            link.send(Message.Name(name).encoded(), machine.id)
        } catch (failure: LinkException) {
            // Any other failure means it isn't connected. It hears the name the next time.
            if (failure.error != LinkError.NotPaired) return
            // It unpaired this phone while the phone wasn't connected, unless this is about an older pairing.
            val isCurrent = machines.secret(machine.id).contentEquals(machine.secret)
            if (pairing == Pairing.Underway || !isCurrent) return
            try {
                link.unpair(machine.id)
            } catch (_: LinkException) {
                // This phone has still forgotten it.
            }
            disconnectIfUnneeded()
        }
    }

    private fun receive(message: ByteArray, from: DeviceID, done: () -> Unit) {
        val known = Message.parse(message)
        if (known is Message.Name) {
            try {
                machines.rename(from, known.name)
            } catch (_: LinkException) {
                // Not saying it arrived makes the machine send it again.
                return
            }
        }
        done()
        if (known == null || requests.receive(known, from)) return
        when (known) {
            is Message.Response -> stop(known.id, from)
            is Message.Next -> stop(known.id, from)
            is Message.Name, is Message.Request, is Message.Cancel -> Unit
        }
    }

    private companion object {
        /** tippi's own relay. A typed code can't name one, so the first one typed is looked for here. */
        val TIPPI_RELAY = RelayAddress.parse("wss://relay.tippi.dev")
        val SHORTEST_PAUSE = 1.seconds
        val LONGEST_PAUSE = 30.seconds
    }
}

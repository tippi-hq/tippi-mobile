package dev.tippi.mobile.push

import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.base64URL
import dev.tippi.mobile.machines.Machine
import dev.tippi.mobile.machines.Phone
import dev.tippi.mobile.machines.Request
import dev.tippi.mobile.machines.fetch
import kotlin.time.Duration.Companion.days
import org.json.JSONObject

/**
 * Sees to it that each paired machine can wake this phone while the user wants that, and none otherwise.
 * Whatever fails is tried again the next time the app is opened.
 */
class WakeKeys(
    private val phone: Phone, private val relay: PushRelay,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var isSettling = false
    private var isAskedAgain = false

    /** The push token, once Google has given this phone one. */
    var token: String? = null

    /** Whether the user wants to be notified. */
    var isAllowed = false

    suspend fun settle() {
        // Once more afterwards, because something has changed since that one began.
        if (isSettling) {
            isAskedAgain = true
            return
        }
        isSettling = true
        try {
            do {
                isAskedAgain = false
                for (id in phone.machines.all.map { it.id }) {
                    // Looked up again each time: it may have been unpaired or paired anew in the meantime.
                    val machine = phone.machines.all.find { it.id == id } ?: continue
                    attempt { if (isAllowed) arrange(machine) else stop(machine) }
                }
                for (key in phone.machines.oldWakeKeys) {
                    val isForgotten = attempt {
                        relay.forget(key)
                        phone.machines.setForgotten(key)
                    }
                    if (!isForgotten) break
                }
            } while (isAskedAgain)
        } finally {
            isSettling = false
        }
    }

    /** Returns whether it worked. */
    private suspend fun attempt(work: suspend () -> Unit): Boolean = try {
        work()
        true
    } catch (_: LinkException) {
        false
    }

    private fun stop(machine: Machine) {
        if (machine.wake != null) phone.machines.setWake(null, machine.id)
    }

    private suspend fun arrange(machine: Machine) {
        val token = token ?: return
        var wake = machine.wake ?: Machine.Wake()
        // A clock that was set back would otherwise put it off for as long.
        val isRecent = wake.registeredAt?.let { now() - it in 0..LASTS } ?: false
        if (!isRecent || wake.token != token) {
            // Kept first, so that a key the relay may know is never lost.
            phone.machines.setWake(wake, machine.id)
            relay.register(wake.key, token)
            wake = Machine.Wake(wake.key, token, now())
            save(wake, machine)
        }
        if (wake.isGiven) return
        val content = JSONObject().put("key", wake.key.base64URL).toString().encodeToByteArray()
        val headers = mapOf("content-type" to "application/json")
        phone.fetch(Request("/v1/notifications/phone/key", "PUT", headers, content), machine.id)
        save(Machine.Wake(wake.key, wake.token, wake.registeredAt, isGiven = true), machine)
    }

    /** Unless it was unpaired or paired anew in the meantime. */
    private fun save(wake: Machine.Wake, machine: Machine) {
        val current = phone.machines.all.find { it.id == machine.id }
        if (!current?.secret.contentEquals(machine.secret) || !current?.wake?.key.contentEquals(wake.key)) {
            throw LinkException(LinkError.NotPaired)
        }
        phone.machines.setWake(wake, machine.id)
    }

    private companion object {
        /** tippi's relay forgets a phone after 90 days. */
        val LASTS = 30.days.inWholeMilliseconds
    }
}

package dev.tippi.mobile.machines

import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.link.Answer
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.FakeRelay
import dev.tippi.mobile.link.PairingCode
import dev.tippi.mobile.link.RelayAddress
import dev.tippi.mobile.link.onMain
import dev.tippi.mobile.link.until
import kotlinx.coroutines.CoroutineScope

/** A phone on a bench: its relays are pretend ones, and answer however the test likes. */
class PhoneBench(val scope: CoroutineScope, file: LockedFile) {
    val machines = Machines(file)
    val relays = mutableListOf<FakeRelay>()
    val hosts = mutableListOf<String>()
    var answer: Answer = { frame, relay -> relay.ok(frame) }

    /** Relays that let nobody in until they are told to. */
    var silentHosts = emptySet<String>()

    val phone = Phone(scope, machines, "Pixel") { address, _ ->
        FakeRelay(isSilent = address.host in silentHosts) { frame, relay -> answer(frame, relay) }.also {
            hosts += address.host
            relays += it
        }
    }

    fun save(machine: DeviceID, relay: String = "relay.example.com") =
        machines.save(byteArrayOf(1), machine, requireNotNull(RelayAddress.parse("wss://$relay")))

    /** Makes this the machine the relays know. */
    fun serve(machine: FakeMachine) {
        answer = { frame, relay -> machine.answer(frame, relay, machines.identity.deviceID) }
    }

    fun refuse(type: String, code: String) {
        val usual = answer
        answer = { frame, relay ->
            if (frame.type == type) relay.refuse(frame, code) else usual(frame, relay)
        }
    }

    suspend fun pair(code: PairingCode) {
        phone.pair(code)
        until { phone.pairing != Phone.Pairing.Underway }
    }

    companion object {
        /** Runs a test on the main thread, with a new phone. */
        fun test(work: suspend (PhoneBench) -> Unit) {
            val folder = InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir
            val file = folder.resolve("test phone")
            file.delete()
            try {
                onMain { scope -> work(PhoneBench(scope, LockedFile(file))) }
            } finally {
                file.delete()
            }
        }
    }
}

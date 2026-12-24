package dev.tippi.mobile.machines

import dev.tippi.mobile.link.Envelope
import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.FakeRelay
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.RelayFrame
import dev.tippi.mobile.link.fromBase64URL
import dev.tippi.mobile.link.now
import dev.tippi.mobile.link.until
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneConnectionTest {
    private val mac = FakeMachine()

    private fun test(work: suspend (PhoneBench) -> Unit) = PhoneBench.test(work)

    private suspend fun PhoneBench.finishPairing() = until { phone.pairing != Phone.Pairing.Underway }

    @Test
    fun theLinkClosesOffScreenAndComesBack() = test { bench ->
        bench.save(mac.id)
        bench.phone.isOnScreen = true
        until { bench.relays.firstOrNull()?.count("send") == 1 }
        bench.phone.isOnScreen = false
        assertTrue(bench.relays[0].isClosed)
        bench.phone.isOnScreen = true
        until { bench.relays.size == 2 && bench.relays[1].count("send") > 0 }
    }

    @Test
    fun aMachineThatUnpairedThisPhoneIsDropped() = test { bench ->
        bench.save(mac.id)
        bench.refuse("send", "not_paired")
        bench.phone.isOnScreen = true
        until { bench.machines.all.isEmpty() }
    }

    @Test
    fun unpairingOfflineReachesTheRelayLater() = test { bench ->
        bench.save(mac.id)
        bench.phone.unpair(bench.machines.all.first())
        assertTrue(bench.machines.all.isEmpty())
        assertEquals(listOf(mac.id), bench.machines.leaving)
        bench.phone.isOnScreen = true
        until { bench.machines.leaving.isEmpty() }
        assertEquals(1, bench.relays.first().count("unpair"))
        // Nobody is left to stay connected for.
        until { bench.relays[0].isClosed }
    }

    @Test
    fun aRelayThatKeepsHangingUpIsNotAskedAgainAtOnce() {
        for (isLeaving in listOf(false, true)) test { bench ->
            bench.save(mac.id)
            if (isLeaving) bench.machines.leave(mac.id)
            bench.answer = { _, relay -> relay.close() }
            bench.phone.isOnScreen = true
            until { bench.relays.firstOrNull()?.isClosed == true }
            val start = now()
            until { bench.relays.size == 2 }
            // Two seconds: it grows from the first failure on.
            assertTrue(now() - start > 1500.milliseconds)
        }
    }

    @Test
    fun aDeadOldRelayDoesNotHoldUpAPairing() = test { bench ->
        bench.save(FakeRelay.stranger, "old.example.com")
        bench.machines.leave(FakeRelay.stranger)
        bench.serve(mac)
        bench.silentHosts = setOf("old.example.com")
        bench.phone.isOnScreen = true
        until { bench.hosts == listOf("old.example.com") }
        val start = now()
        bench.pair(mac.code("new.example.com"))
        // Waiting for the old relay would take 15 seconds.
        assertTrue(now() - start < 10.seconds)
        assertEquals(listOf(mac.id), bench.machines.all.map { it.id })
        // Only the old relay knew the machine that left.
        assertEquals(0, bench.relays[1].count("unpair"))
    }

    @Test
    fun leavingNeverEndsANewPairing() = test { bench ->
        bench.save(mac.id)
        bench.machines.leave(mac.id)
        bench.serve(mac)
        bench.silentHosts = setOf("relay.example.com")
        bench.phone.isOnScreen = true
        until { bench.relays.size == 1 }
        bench.phone.pair(mac.code())
        bench.relays[0].letIn()
        until { mac.received.isNotEmpty() }
        assertEquals(Phone.Pairing.Idle, bench.phone.pairing)
        assertEquals(listOf(mac.id), bench.machines.all.map { it.id })
        assertTrue(mac.isPaired)
        assertEquals(0, bench.relays[0].count("unpair"))
    }

    @Test
    fun aSlowLeavingNeverEndsANewPairing() = test { bench ->
        for (machine in listOf(FakeRelay.stranger, mac.id)) {
            bench.save(machine)
            bench.machines.leave(machine)
        }
        bench.serve(mac)
        val usual = bench.answer
        var held: RelayFrame? = null
        bench.answer = { frame, relay ->
            if (frame.device("peer") == FakeRelay.stranger) held = frame else usual(frame, relay)
        }
        bench.phone.isOnScreen = true
        until { held != null }
        bench.pair(mac.code())
        bench.relays[0].ok(requireNotNull(held))
        until { FakeRelay.stranger !in bench.machines.leaving }
        delay(50.milliseconds)
        assertEquals(listOf(mac.id), bench.machines.all.map { it.id })
        assertTrue(mac.isPaired)
    }

    @Test
    fun aConnectionMadeForPairingServesEveryMachine() = test { bench ->
        bench.save(FakeRelay.stranger)
        bench.serve(mac)
        val usual = bench.answer
        var greeted = 0
        bench.answer = { frame, relay ->
            if (frame.device("to") == FakeRelay.stranger) {
                greeted += 1
                relay.ok(frame)
            } else usual(frame, relay)
        }
        bench.silentHosts = setOf("relay.example.com")
        bench.phone.isOnScreen = true
        until { bench.relays.size == 1 }
        bench.phone.pair(mac.code())
        bench.relays[0].letIn()
        until { greeted > 0 && mac.received.isNotEmpty() }
        assertEquals(1, bench.relays.size)
    }

    @Test
    fun onlyOneConnectionIsEverOpen() = test { bench ->
        bench.save(FakeRelay.stranger, "old.example.com")
        bench.machines.leave(FakeRelay.stranger)
        bench.serve(mac)
        bench.silentHosts = setOf("old.example.com", "new.example.com")
        bench.phone.isOnScreen = true
        until { bench.relays.size == 1 }
        bench.relays[0].close()
        bench.phone.pair(mac.code("new.example.com"))
        // Longer than the wait before the old relay would be tried again.
        delay(2500.milliseconds)
        assertEquals(listOf("old.example.com", "new.example.com"), bench.hosts)
        bench.relays[1].letIn()
        bench.finishPairing()
        assertEquals(listOf(mac.id), bench.machines.all.map { it.id })
        bench.phone.isOnScreen = false
        assertEquals(listOf(true, true), bench.relays.map { it.isClosed })
    }

    @Test
    fun theLastMachineCanBePairedAnewAfterAFailure() = test { bench ->
        bench.save(mac.id)
        bench.refuse("send", "offline")
        bench.phone.isOnScreen = true
        bench.pair(mac.code())
        assertEquals(Phone.Pairing.Failed(LinkError.Offline), bench.phone.pairing)
        bench.serve(mac)
        bench.pair(mac.code())
        assertEquals(Phone.Pairing.Idle, bench.phone.pairing)
        assertArrayEquals(mac.pairSecret, bench.machines.secret(mac.id))
    }

    @Test
    fun aConnectionThatIsStillOpeningClosesOffScreen() = test { bench ->
        bench.save(mac.id)
        bench.silentHosts = setOf("relay.example.com")
        bench.phone.isOnScreen = true
        until { bench.relays.size == 1 }
        bench.phone.isOnScreen = false
        bench.phone.isOnScreen = true
        until { bench.relays.size == 2 }
        val (old, new) = bench.relays
        assertEquals(listOf(true, false), listOf(old.isClosed, new.isClosed))
        // The relay ends a phone's older connections whenever one signs in, so a late one would do harm.
        old.letIn()
        new.letIn()
        until { new.count("send") > 0 }
        assertEquals(listOf(false, true), listOf(old.hasSignedIn, new.hasSignedIn))
    }

    @Test
    fun theWaitStartsOverOnScreen() = test { bench ->
        bench.save(mac.id)
        bench.answer = { _, relay -> relay.close() }
        bench.phone.isOnScreen = true
        until { bench.relays.firstOrNull()?.isClosed == true }
        bench.phone.isOnScreen = false
        bench.phone.isOnScreen = true
        until { bench.relays.size == 2 && bench.relays[1].isClosed }
        val start = now()
        until { bench.relays.size == 3 }
        assertTrue(now() - start < 3.seconds)
    }

    @Test
    fun alreadyBeingOnScreenChangesNothing() = test { bench ->
        bench.save(mac.id)
        bench.refuse("send", "offline")
        bench.phone.isOnScreen = true
        until { bench.relays.firstOrNull()?.count("send") == 1 }
        bench.phone.isOnScreen = true
        delay(50.milliseconds)
        assertEquals(1, bench.relays[0].count("send"))
    }

    @Test
    fun oneLeavingThatFailsDoesNotHoldUpTheRest() = test { bench ->
        for (machine in listOf(FakeRelay.stranger, mac.id)) {
            bench.save(machine)
            bench.machines.leave(machine)
        }
        bench.answer = { frame, relay ->
            if (frame.device("peer") == FakeRelay.stranger) relay.refuse(frame, "internal") else relay.ok(frame)
        }
        bench.phone.isOnScreen = true
        until { bench.machines.leaving == listOf(FakeRelay.stranger) }
    }

    @Test
    fun theLastLeavingDoesNotEndTheConnectionOfAPairing() = test { bench ->
        bench.save(FakeRelay.stranger)
        bench.machines.leave(FakeRelay.stranger)
        bench.serve(mac)
        val usual = bench.answer
        var unpair: RelayFrame? = null
        var join: RelayFrame? = null
        bench.answer = { frame, relay ->
            when (frame.type) {
                "unpair" -> unpair = frame
                "join" -> join = frame
                else -> usual(frame, relay)
            }
        }
        bench.phone.isOnScreen = true
        until { unpair != null }
        bench.phone.pair(mac.code())
        until { join != null }
        bench.relays[0].ok(requireNotNull(unpair))
        until { bench.machines.leaving.isEmpty() }
        delay(50.milliseconds)
        usual(requireNotNull(join), bench.relays[0])
        bench.finishPairing()
        assertEquals(Phone.Pairing.Idle, bench.phone.pairing)
        assertEquals(listOf(mac.id), bench.machines.all.map { it.id })
    }

    @Test
    fun aLateRefusalNeverEndsANewPairing() = test { bench ->
        bench.serve(mac)
        val usual = bench.answer
        var held: RelayFrame? = null
        bench.answer = { frame, relay ->
            val envelope = frame["payload"]?.fromBase64URL()?.let(Envelope::parse)
            if (held == null && envelope?.kind == Envelope.Kind.Record) held = frame else usual(frame, relay)
        }
        bench.phone.isOnScreen = true
        bench.pair(mac.code())
        until { held != null }
        // The greeting of the first pairing is still on its way when the second one is done.
        bench.pair(mac.code())
        bench.relays[0].refuse(requireNotNull(held), "not_paired")
        until { mac.received.isNotEmpty() }
        delay(50.milliseconds)
        assertArrayEquals(mac.pairSecret, bench.machines.secret(mac.id))
        assertTrue(mac.isPaired)
    }
}

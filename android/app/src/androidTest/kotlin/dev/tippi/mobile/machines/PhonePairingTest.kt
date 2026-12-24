package dev.tippi.mobile.machines

import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.FakeRelay
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.PairingCode
import dev.tippi.mobile.link.RelayFrame
import dev.tippi.mobile.link.now
import dev.tippi.mobile.link.until
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePairingTest {
    private val mac = FakeMachine()

    private fun test(work: suspend (PhoneBench) -> Unit) = PhoneBench.test { bench ->
        bench.serve(mac)
        bench.phone.isOnScreen = true
        work(bench)
    }

    private fun typed(text: String) = requireNotNull(PairingCode.parse(text))

    @Test
    fun aScannedCodePairs() = test { bench ->
        bench.phone.ask(mac.code())
        bench.phone.answer(true)
        until { mac.received.isNotEmpty() }
        assertEquals(Phone.Pairing.Idle, bench.phone.pairing)
        assertEquals(listOf(mac.id), bench.machines.all.map { it.id })
        assertArrayEquals(mac.pairSecret, bench.machines.secret(mac.id))
        assertEquals("relay.example.com", bench.machines.relay?.host)
        assertEquals(listOf<Message?>(Message.Name("Pixel")), mac.received)
        assertEquals(1, bench.relays.size)
    }

    @Test
    fun aTypedCodePairs() = test { bench ->
        bench.pair(typed(mac.typedCode.lowercase()))
        assertEquals(Phone.Pairing.Idle, bench.phone.pairing)
        assertArrayEquals(mac.pairSecret, bench.machines.secret(mac.id))
        until { mac.received == listOf<Message?>(Message.Name("Pixel")) }
    }

    @Test
    fun aPairingTheRelayDoesNotConfirmIsUndone() = test { bench ->
        bench.refuse("confirm", "not_paired")
        bench.pair(mac.code())
        assertEquals(Phone.Pairing.Failed(LinkError.NotPaired), bench.phone.pairing)
        assertTrue(bench.machines.all.isEmpty())
        assertFalse(mac.isPaired)
    }

    @Test
    fun aLinkDoesNothingUntilTheUserAgrees() = test { bench ->
        val code = mac.code()
        bench.phone.ask(code)
        assertEquals(Phone.Pairing.Asking(code), bench.phone.pairing)
        bench.phone.answer(false)
        assertEquals(Phone.Pairing.Idle, bench.phone.pairing)
        // An answer to nothing is nothing.
        bench.phone.answer(true)
        assertEquals(Phone.Pairing.Idle, bench.phone.pairing)
        assertTrue(bench.relays.isEmpty())
    }

    @Test
    fun aSecondLinkCannotReplaceTheOneOnScreen() = test { bench ->
        val first = mac.code()
        bench.phone.ask(first)
        bench.phone.ask(FakeMachine().code("evil.example.com"))
        assertEquals(Phone.Pairing.Asking(first), bench.phone.pairing)
    }

    @Test
    fun aCodeForAnotherRelayIsRefused() = test { bench ->
        bench.pair(mac.code())
        bench.pair(FakeMachine().code("other.example.com"))
        assertEquals(Phone.Pairing.Failed(LinkError.DifferentRelay), bench.phone.pairing)
        assertFalse("other.example.com" in bench.hosts)
    }

    @Test
    fun aFailedFirstPairingDoesNotTieThePhoneToThatRelay() = test { bench ->
        bench.refuse("join", "invite_invalid")
        bench.pair(mac.code())
        assertEquals(Phone.Pairing.Failed(LinkError.CodeUnknown), bench.phone.pairing)
        bench.pair(mac.code("other.example.com"))
        assertEquals(Phone.Pairing.Failed(LinkError.CodeUnknown), bench.phone.pairing)
        assertFalse(bench.phone.mayNeedToScan)
        assertEquals(listOf("relay.example.com", "other.example.com"), bench.hosts)
    }

    @Test
    fun theFirstTypedCodeUsesTippisRelay() = test { bench ->
        bench.refuse("find", "invite_invalid")
        bench.pair(typed("ABCDE-FGHIJ"))
        assertEquals(Phone.Pairing.Failed(LinkError.CodeUnknown), bench.phone.pairing)
        assertTrue(bench.phone.mayNeedToScan)
        assertEquals(listOf("relay.tippi.dev"), bench.hosts)
    }

    @Test
    fun aNewConnectionFollowsTooManyTries() = test { bench ->
        bench.pair(mac.code())
        bench.refuse("find", "too_many_finds")
        bench.pair(typed("ABCDE-FGHIK"))
        assertEquals(Phone.Pairing.Failed(LinkError.TooManyFinds), bench.phone.pairing)
        until { bench.relays.size == 2 }
        bench.refuse("find", "invite_invalid")
        bench.pair(typed("ABCDE-FGHIL"))
        assertEquals(Phone.Pairing.Failed(LinkError.CodeUnknown), bench.phone.pairing)
        assertFalse(bench.phone.mayNeedToScan)
    }

    @Test
    fun nothingIsPairedOffScreen() = test { bench ->
        bench.phone.isOnScreen = false
        bench.pair(mac.code())
        assertEquals(Phone.Pairing.Failed(LinkError.Closed), bench.phone.pairing)
        assertTrue(bench.relays.isEmpty())
    }

    @Test
    fun leavingTheAppEndsAPairingThatIsStillConnecting() = test { bench ->
        bench.silentHosts = setOf("relay.example.com")
        val start = now()
        bench.phone.pair(mac.code())
        until { bench.relays.size == 1 }
        bench.phone.isOnScreen = false
        bench.phone.isOnScreen = true
        until { bench.phone.pairing != Phone.Pairing.Underway }
        assertEquals(Phone.Pairing.Failed(LinkError.SignInFailed), bench.phone.pairing)
        assertTrue(now() - start < 10.seconds)
    }

    @Test
    fun aMachineThatUnpairsHalfwayIsNotPaired() = test { bench ->
        val usual = bench.answer
        bench.answer = { frame, relay ->
            if (frame.type == "confirm") relay.tell(RelayFrame("unpaired", "peer" to mac.id.text))
            usual(frame, relay)
        }
        bench.pair(mac.code())
        assertEquals(Phone.Pairing.Failed(LinkError.NotPaired), bench.phone.pairing)
        assertTrue(bench.machines.all.isEmpty())
    }

    @Test
    fun theRelayOfAFailedPairingHearsNothingElse() = test { bench ->
        bench.save(FakeRelay.stranger, "old.example.com")
        bench.machines.leave(FakeRelay.stranger)
        bench.silentHosts = setOf("old.example.com")
        bench.refuse("join", "invite_invalid")
        bench.pair(mac.code("new.example.com"))
        val new = bench.relays[bench.hosts.indexOf("new.example.com")]
        until { new.isClosed }
        assertEquals(0, new.count("unpair"))
        assertEquals(listOf(FakeRelay.stranger), bench.machines.leaving)
    }
}

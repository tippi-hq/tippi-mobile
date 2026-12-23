package dev.tippi.mobile.machines

import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.PairingCode
import dev.tippi.mobile.link.until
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
        assertEquals(listOf("relay.example.com", "other.example.com"), bench.hosts)
    }

    @Test
    fun theFirstTypedCodeUsesTippisRelay() = test { bench ->
        bench.refuse("find", "invite_invalid")
        bench.pair(typed("ABCD-EFGH"))
        assertEquals(Phone.Pairing.Failed(LinkError.CodeUnknown), bench.phone.pairing)
        assertEquals(listOf("relay.tippi.dev"), bench.hosts)
    }

    @Test
    fun aNewConnectionFollowsTooManyTries() = test { bench ->
        bench.pair(mac.code())
        bench.refuse("find", "too_many_finds")
        bench.pair(typed("ABCD-EFGJ"))
        assertEquals(Phone.Pairing.Failed(LinkError.TooManyFinds), bench.phone.pairing)
        until { bench.relays.size == 2 }
    }
}

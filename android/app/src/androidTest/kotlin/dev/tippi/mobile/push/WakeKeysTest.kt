package dev.tippi.mobile.push

import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.base64URL
import dev.tippi.mobile.machines.Message
import dev.tippi.mobile.machines.PhoneBench
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeKeysTest {
    private val mac = FakeMachine()

    /** tippi's relay, as far as it hears from the phone. */
    private val heard = mutableListOf<Pair<String, Map<String, String>>>()
    private val hashes = mutableListOf<ByteArray>()
    private var status = 204
    private val asked get() = heard.map { it.first.substringAfterLast('/') }
    private val relay = PushRelay({ hashes += it; "proof" }) { url, json ->
        val content = JSONObject(json)
        heard += url to content.keys().asSequence().associateWith(content::getString)
        status
    }

    private var time = 1_800_000_000_000

    /** The keys that the machine was given. */
    private val given
        get() = mac.received.filterIsInstance<Message.Request>()
            .filter { it.method == "PUT" && it.path == "/v1/notifications/phone/key" }
            .map { JSONObject(it.part.content.decodeToString()).getString("key") }

    private fun test(work: suspend (PhoneBench, WakeKeys) -> Unit) = PhoneBench.test { bench ->
        bench.serve(mac)
        mac.reply = {
            if (it is Message.Request) listOf(Message.Response(it.id, 204, emptyMap(), Message.Part()))
            else emptyList()
        }
        bench.phone.isOnScreen = true
        bench.pair(mac.code())
        val keys = WakeKeys(bench.phone, relay) { time }
        keys.isAllowed = true
        keys.token = TOKEN
        work(bench, keys)
    }

    private val PhoneBench.wake get() = machines.all.first().wake

    @Test
    fun aMachineCanWakeThisPhoneOnceTheRelayKnowsItsKey() = test { bench, keys ->
        keys.settle()
        val key = requireNotNull(bench.wake).key.base64URL
        val content = mapOf("platform" to "android", "key" to key, "token" to TOKEN, "proof" to "proof")
        assertEquals("https://relay.tippi.dev/v1/push/register" to content, heard.single())
        assertEquals(listOf(key), given)
        keys.settle()
        assertEquals(listOf("register"), asked)
        assertEquals(1, given.size)
    }

    /** tippi cloud's own code makes the same hash of this. */
    @Test
    fun theProofCoversTheHostTheKeyAndTheToken() = test { _, _ ->
        relay.register(ByteArray(32) { 7 }, "ab".repeat(32))
        assertEquals(
            "3c9e0e2deffb96cd426cb229b002970d9e53730dc554a97a967bc7ff30f2007c", hashes.single().toHexString())
    }

    @Test
    fun itRegistersAgainForANewTokenAndEveryMonth() = test { _, keys ->
        keys.settle()
        keys.token = "another"
        keys.settle()
        time += 31.days.inWholeMilliseconds
        keys.settle()
        assertEquals(3, asked.size)
        // A clock that was set back changes nothing about that.
        time -= 1.hours.inWholeMilliseconds
        keys.settle()
        assertEquals(List(4) { "register" }, asked)
        assertEquals(1, given.toSet().size)
        // Again each time, because the machine may have dropped a key that no longer worked.
        assertEquals(4, given.size)
    }

    @Test
    fun aKeyIsForgottenWhenNotificationsAreOffOrTheMachineIsUnpaired() = test { bench, keys ->
        keys.settle()
        val first = requireNotNull(bench.wake).key.base64URL
        keys.isAllowed = false
        // The relay can't be reached at first.
        status = 503
        keys.settle()
        assertEquals(1, bench.machines.oldWakeKeys.size)
        status = 204
        keys.settle()
        assertEquals(mapOf("key" to first), heard.last().second)
        assertNull(bench.wake)
        assertTrue(bench.machines.oldWakeKeys.isEmpty())
        keys.isAllowed = true
        keys.settle()
        bench.phone.unpair(bench.machines.all.single())
        keys.settle()
        assertEquals(listOf("register", "forget"), asked.takeLast(2))
    }

    @Test
    fun whatTheRelayRefusesIsTriedAgainWithTheSameKey() = test { bench, keys ->
        status = 403
        keys.settle()
        assertTrue(given.isEmpty())
        val key = bench.wake?.key?.base64URL
        assertNotNull(key)
        status = 204
        keys.settle()
        assertEquals(listOf(key), given)
    }

    @Test
    fun aMachineThatIsAwayIsGivenItsKeyLater() = test { bench, keys ->
        bench.refuse("send", "offline")
        keys.settle()
        assertFalse(requireNotNull(bench.wake).isGiven)
        bench.serve(mac)
        keys.settle()
        assertEquals(listOf("register"), asked)
        assertTrue(requireNotNull(bench.wake).isGiven)
    }

    @Test
    fun aMachineThatIsPairedAnewIsGivenItsKeyAgain() = test { bench, keys ->
        keys.settle()
        bench.pair(mac.code())
        keys.settle()
        assertEquals(2, given.size)
        assertEquals(1, given.toSet().size)
        assertEquals(listOf("register"), asked)
    }

    private companion object {
        const val TOKEN = "cIk7TESTinstallation-id"
    }
}

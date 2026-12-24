package dev.tippi.mobile.machines

import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.FakeRelay
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.Primitives
import dev.tippi.mobile.link.assertFails
import dev.tippi.mobile.link.onMain
import dev.tippi.mobile.link.until
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestsTest {
    /** Collects what comes of a request. */
    private class Log {
        val answers = mutableListOf<String>()
        val isOver get() = answers.lastOrNull() in setOf("Ended", "Lost")

        fun add(answer: Answer) {
            answers += if (answer is Answer.Content) answer.content.decodeToString() else answer.toString()
        }
    }

    /** A new machine, paired and connected. */
    private fun test(work: suspend (PhoneBench, FakeMachine) -> Unit) = PhoneBench.test { bench ->
        val mac = FakeMachine()
        bench.serve(mac)
        bench.phone.isOnScreen = true
        bench.pair(mac.code())
        until { mac.received.size == 1 }
        work(bench, mac)
    }

    private val FakeMachine.asked get() = received.filterIsInstance<Message.Request>()
    private val FakeMachine.cancelled get() = received.filterIsInstance<Message.Cancel>().map { it.id }

    private fun FakeMachine.answerWith(answer: (Message.Request) -> List<Message>) {
        reply = { if (it is Message.Request) answer(it) else emptyList() }
    }

    private fun content(text: String, more: Boolean = false) = Message.Part(text.encodeToByteArray(), more)

    @Test
    fun anAnswerArrivesBitByBit() = test { bench, mac ->
        val log = Log()
        mac.answerWith {
            listOf(
                Message.Response(it.id, 200, mapOf("etag" to "1"), content("one ", more = true)),
                Message.Next(it.id, 1, Message.Part(more = true)), Message.Next(it.id, 2, content("two")))
        }
        bench.phone.ask(Request("/v1/x?y=1", headers = mapOf("range" to "bytes=0-")), mac.id, log::add)
        until { log.isOver }
        assertEquals(listOf("Started(status=200, headers={etag=1})", "one ", "two", "Ended"), log.answers)
        val request = mac.asked.single()
        assertEquals(
            listOf("GET", "/v1/x?y=1", mapOf("range" to "bytes=0-")),
            listOf(request.method, request.path, request.headers))
    }

    @Test
    fun aLargeRequestGoesInNumberedParts() = test { bench, mac ->
        val large = Primitives.random(100_000)
        bench.phone.ask(Request("/v1/x", "POST", content = large), mac.id) {}
        until { mac.received.size == 4 }
        val rest = mac.received.filterIsInstance<Message.Next>()
        assertEquals(listOf(1 to true, 2 to false), rest.map { it.number to it.part.more })
        val together = rest.fold(mac.asked.single().part.content) { all, next -> all + next.part.content }
        assertArrayEquals(large, together)
    }

    /** The relay may drop a message. What is left must never pass for the whole. */
    @Test
    fun aHoleInAnAnswerEndsIt() {
        for (number in listOf(3, 0, 1)) test { bench, mac ->
            val log = Log()
            mac.answerWith {
                listOf(
                    Message.Response(it.id, 200, emptyMap(), content("a", more = true)),
                    Message.Next(it.id, 1, content("b", more = true)), Message.Next(it.id, number, content("d")))
            }
            val id = bench.phone.ask(Request("/v1/x"), mac.id, log::add)
            until { log.isOver }
            assertEquals("Lost", log.answers.last())
            assertFalse("d" in log.answers)
            until { mac.cancelled == listOf(id) }
        }
    }

    @Test
    fun anAnswerWithoutItsStartIsNoAnswer() = test { bench, mac ->
        val log = Log()
        val id = bench.phone.ask(Request("/v1/x"), mac.id, log::add)
        until { mac.asked.size == 1 }
        mac.say(Message.Next(id, 1, content("b")), bench.relays.last())
        until { log.isOver }
        assertEquals(listOf("Lost"), log.answers)
    }

    @Test
    fun onlyTheMachineThatWasAskedMayAnswer() = onMain { scope ->
        val mac = FakeMachine().id
        val requests = Requests(scope)
        val log = Log()
        val id = requests.ask(Request("/"), mac, { throw LinkException(LinkError.Closed) }, log::add)
        val answer = Message.Response(id, 200, emptyMap(), Message.Part())
        assertFalse(requests.receive(answer, FakeRelay.stranger))
        assertFalse(requests.receive(Message.Next(id, 0, Message.Part()), FakeRelay.stranger))
        assertTrue(requests.receive(Message.Cancel(id), FakeRelay.stranger))
        assertTrue(log.answers.isEmpty())
        assertTrue(requests.receive(answer, mac))
        assertEquals(listOf("Started(status=200, headers={})", "Ended"), log.answers)
        // Nor may it answer twice.
        assertFalse(requests.receive(answer, mac))
        assertEquals(2, log.answers.size)
    }

    @Test
    fun anAnswerStartsOnlyOnce() = onMain { scope ->
        val mac = FakeMachine().id
        val requests = Requests(scope)
        val log = Log()
        val id = requests.ask(Request("/"), mac, { throw LinkException(LinkError.Closed) }, log::add)
        val start = Message.Response(id, 200, emptyMap(), Message.Part(more = true))
        assertTrue(requests.receive(start, mac))
        assertFalse(requests.receive(start, mac))
        assertEquals(listOf("Started(status=200, headers={})"), log.answers)
    }

    @Test
    fun aCancelledRequestIsOverOnBothSides() = test { bench, mac ->
        val log = Log()
        val id = bench.phone.ask(Request("/v1/x"), mac.id, log::add)
        until { mac.asked.size == 1 }
        bench.phone.cancel(id)
        until { mac.cancelled == listOf(id) }
        mac.say(Message.Response(id, 200, emptyMap(), Message.Part()), bench.relays.last())
        // The machine hasn't heard yet, so it is told again.
        until { mac.cancelled.size == 2 }
        assertTrue(log.answers.isEmpty())
    }

    @Test
    fun aRequestEndsWithWhateverCarriedIt() {
        for (how in listOf("cancel", "drop", "unpair", "leave")) test { bench, mac ->
            val log = Log()
            val id = bench.phone.ask(Request("/v1/x"), mac.id, log::add)
            until { mac.asked.size == 1 }
            when (how) {
                "cancel" -> mac.say(Message.Cancel(id), bench.relays.last())
                "drop" -> bench.relays.last().close()
                "unpair" -> bench.phone.unpair(bench.machines.all.first())
                else -> bench.phone.isOnScreen = false
            }
            until { log.isOver }
            assertEquals(how, listOf("Lost"), log.answers)
        }
    }

    @Test
    fun unpairingOneMachineOfSeveralEndsItsRequests() = test { bench, mac ->
        val log = Log()
        bench.phone.ask(Request("/v1/x"), mac.id, log::add)
        until { mac.asked.size == 1 }
        // The connection stays, for this one.
        bench.save(FakeRelay.stranger)
        bench.phone.unpair(bench.machines.all.first())
        assertEquals(listOf("Lost"), log.answers)
    }

    @Test
    fun whatAMachineStillOwedIsLostOnceItIsGone() = onMain { scope ->
        val mac = FakeMachine().id
        for (error in listOf(LinkError.Offline, LinkError.SessionLost)) {
            val requests = Requests(scope)
            val logs = List(3) { Log() }
            val id = requests.ask(Request("/"), mac, { awaitCancellation() }, logs[0]::add)
            requests.receive(Message.Response(id, 200, emptyMap(), Message.Part(more = true)), mac)
            requests.ask(Request("/"), FakeRelay.stranger, { awaitCancellation() }, logs[1]::add)
            requests.ask(Request("/"), mac, { throw LinkException(error) }, logs[2]::add)
            until { logs[0].isOver && logs[2].isOver }
            // Another machine has nothing to do with it.
            assertEquals(listOf("Lost", null, "Lost"), logs.map { it.answers.lastOrNull() })
        }
    }

    @Test
    fun aSilentMachineIsGivenUpOn() = onMain { scope ->
        val mac = FakeMachine().id
        val requests = Requests(scope, silenceLimit = 200.milliseconds)
        val logs = listOf(Log(), Log())
        val ids = logs.map { requests.ask(Request("/"), mac, { awaitCancellation() }, it::add) }
        requests.receive(Message.Response(ids[0], 200, emptyMap(), Message.Part(more = true)), mac)
        for (number in 1..4) {
            delay(100.milliseconds)
            assertTrue(requests.receive(Message.Next(ids[0], number, Message.Part(more = true)), mac))
        }
        // Nothing else will come from it either.
        until { logs.all { it.isOver } }
        assertEquals(listOf("Lost", "Lost"), logs.map { it.answers.last() })
    }

    @Test
    fun aDownloadIsWholeOrAnError() = test { bench, mac ->
        mac.answerWith {
            fun start(status: Int, part: Message.Part) = Message.Response(it.id, status, emptyMap(), part)
            when (it.path) {
                "/whole" -> listOf(start(200, content("a", more = true)), Message.Next(it.id, 1, content("b")))
                "/cut" -> listOf(start(200, content("a", more = true)), Message.Cancel(it.id))
                "/missing" -> listOf(start(404, content("no")))
                "/silent" -> emptyList()
                "/stops" -> listOf(start(200, content("a", more = true)))
                else -> {
                    val part = Message.Part(ByteArray(1024 * 1024), more = true)
                    listOf(start(200, part)) + (1..10).map { number -> Message.Next(it.id, number, part) }
                }
            }
        }
        val phone = bench.phone
        assertEquals("ab", phone.download("/whole", mac.id).decodeToString())
        assertFails(LinkError.Closed) { phone.download("/cut", mac.id) }
        assertFails(LinkError.Refused) { phone.download("/missing", mac.id) }
        assertFails(LinkError.Refused) { phone.download("/endless", mac.id) }
        for (path in listOf("/silent", "/stops")) {
            assertFails(LinkError.Timeout) { phone.download(path, mac.id, patience = 200.milliseconds) }
        }
        // The machine stops working on the ones that nobody waits for any more.
        val dropped = mac.asked.filter { it.path in setOf("/endless", "/silent", "/stops") }.map { it.id }
        until { mac.cancelled.containsAll(dropped) }
    }

    /** Each part would otherwise buy it more time. */
    @Test
    fun aSlowAnswerHasToBeWholeWithinTheLimit() = test { bench, mac ->
        mac.reply = {
            if (it is Message.Request) {
                bench.scope.launch {
                    for (number in 1..20) {
                        delay(50.milliseconds)
                        mac.say(Message.Next(it.id, number, content("a", more = number < 20)), bench.relays.last())
                    }
                }
                listOf(Message.Response(it.id, 200, emptyMap(), content("a", more = true)))
            } else emptyList()
        }
        assertFails(LinkError.Timeout) { bench.phone.fetch(Request("/slow"), mac.id, limit = 400.milliseconds) }
    }

    @Test
    fun anAnswerCanBeAsLargeAsWasAskedForAndNoLarger() = test { bench, mac ->
        mac.reply = {
            if (it is Message.Request) listOf(Message.Response(it.id, 204, emptyMap(), content("1234")))
            else emptyList()
        }
        assertEquals(4, bench.phone.fetch(Request("/v1/x"), mac.id, largest = 4).size)
        assertFails(LinkError.Refused) { bench.phone.fetch(Request("/v1/x"), mac.id, largest = 3) }
    }
}

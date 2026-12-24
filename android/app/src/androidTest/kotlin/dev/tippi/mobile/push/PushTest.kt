package dev.tippi.mobile.push

import android.content.Context
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.until
import dev.tippi.mobile.machines.Message
import dev.tippi.mobile.machines.PhoneBench
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a push leads to. */
class PushTest {
    private val mac = FakeMachine()
    private val board = FakeBoard()

    /** Paired, with the app closed. */
    private fun test(work: suspend Paired.() -> Unit) = PhoneBench.test { bench ->
        bench.serve(mac)
        bench.phone.isOnScreen = true
        bench.pair(mac.code())
        bench.phone.isOnScreen = false
        Paired(bench, bench.notices(board)).work()
    }

    private class Paired(val bench: PhoneBench, val notices: Notices)

    private fun notice(id: String, chat: String = CHAT, body: String = "Send it?") = JSONObject()
        .put("id", id).put("type", "approval").put("urgency", "time-sensitive").put("sessionId", chat)
        .put("focusId", JSONObject.NULL).put("title", "Ada").put("body", body)

    /** Has the machine tell this whenever it is asked for news. */
    private fun tell(vararg notices: JSONObject, withdrawn: List<String> = emptyList()) {
        val news = JSONObject().put("notices", JSONArray(notices)).put("withdrawn", JSONArray(withdrawn))
        answer(news.toString())
    }

    private fun answer(news: String) {
        mac.reply = {
            when {
                it !is Message.Request -> emptyList()
                it.method == "GET" ->
                    listOf(Message.Response(it.id, 200, emptyMap(), Message.Part(news.encodeToByteArray())))
                else -> listOf(Message.Response(it.id, 204, emptyMap(), Message.Part()))
            }
        }
    }

    /** What the machine has heard: the IDs of what is shown, and of what is taken back. */
    private val told
        get() = mac.received.filterIsInstance<Message.Request>()
            .filter { it.method == "POST" && it.path == "/v1/notifications/phone/news/told" }
            .map { request ->
                val content = JSONObject(request.part.content.decodeToString())
                listOf("shown", "withdrawn").map { name ->
                    val ids = content.getJSONArray(name)
                    List(ids.length()) { ids.getString(it) }
                }
            }

    @Test
    fun aPushBecomesTheNews() = test {
        tell(notice("approval:1"), notice("task:2", body = "Done"))
        notices.showNews()
        val first = board.all.first()
        assertEquals(listOf("Ada", "Send it?", null, true), listOf(first.title, first.body, first.machine, first.isUrgent))
        assertEquals(mac.id, first.origin.machine)
        assertEquals("/chat/$CHAT", first.origin.chat.path)
        assertEquals(listOf("Send it?", "Done"), board.bodies)
        assertFalse(board.hasUnnamed)
        assertEquals(listOf(listOf(listOf("approval:1", "task:2"), emptyList())), told)
        // The app isn't on screen, so nothing stays open.
        assertTrue(bench.relays.last().isClosed)
    }

    @Test
    fun whatIsOnThePhoneIsNotShownTwiceAndWhatIsOverGoes() = test {
        tell(notice("approval:1"), notice("task:2", body = "Done"))
        notices.showNews()
        // It never heard that they were shown.
        tell(notice("task:2", body = "Done"), notice("task:3", body = "More"), withdrawn = listOf("approval:1"))
        notices.showNews()
        assertEquals(listOf("Done", "More"), board.bodies)
        tell(withdrawn = listOf("task:2", "task:3"))
        notices.showNews()
        assertTrue(board.all.isEmpty())
        // The machine has answered, so there is nothing to say.
        assertFalse(board.hasUnnamed)
        assertEquals(listOf(emptyList(), listOf("task:2", "task:3")), told.last())
    }

    @Test
    fun aNoticeCanTakeThePlaceOfOneThatIsOver() = test {
        tell(notice("question:1"))
        notices.showNews()
        tell(notice("question:1", body = "Again?"), withdrawn = listOf("question:1"))
        notices.showNews()
        assertEquals(listOf("Again?"), board.bodies)
    }

    /** Android would end the app for it, at every push. */
    @Test
    fun aNoticeWithAHugeIDIsRefused() = test {
        tell(notice("a".repeat(200_000)))
        notices.showNews()
        assertTrue(board.all.isEmpty())
    }

    @Test
    fun aMachineCanNotBuryTheUserInNotices() = test {
        tell(*Array(80) { notice("task:$it") })
        notices.showNews()
        assertEquals(50, board.all.size)
    }

    @Test
    fun withoutTheMachineThePushSaysOnlyThatThereIsNews() = test {
        bench.refuse("send", "offline")
        notices.showNews()
        assertTrue(board.hasUnnamed && board.all.isEmpty())
        bench.serve(mac)
        tell(notice("approval:1"))
        notices.showNews()
        assertFalse(board.hasUnnamed)
    }

    /** These would become part of an address. */
    @Test
    fun aNoticeThatLeadsElsewhereIsRefused() {
        for (chat in listOf("", "../../settings", "01ARZ3NDEKTSV4RRFFQ69G5FA?", "https://example.com/v1/phones")) {
            test {
                tell(notice("approval:1", chat = chat))
                notices.showNews()
                assertTrue(board.all.isEmpty())
                assertTrue(told.isEmpty())
            }
            assertNull(ChatPlace.of(CHAT, chat))
        }
        assertNull(News.parse("[".repeat(100_000).encodeToByteArray()))
        assertNull(News.parse("{\"notices\":[]}".encodeToByteArray()))
    }

    @Test
    fun onScreenTheAppShowsTheNewsButNotOfTheChatInView() = test {
        tell(notice("approval:1"), notice("task:2", chat = OTHER, body = "Done"))
        bench.phone.isOnScreen = true
        notices.visible = Notices.VisibleChat(mac.id, CHAT)
        notices.showNews()
        assertEquals(listOf("Done"), board.bodies)
        assertEquals(listOf(listOf("approval:1", "task:2"), emptyList()), told.single())
        assertFalse(bench.relays.last().isClosed)
        notices.visible = Notices.VisibleChat(mac.id, OTHER)
        assertTrue(board.all.isEmpty())
    }

    @Test
    fun twoPushesAtOnceShowANoticeOnce() = test {
        tell(notice("approval:1"))
        val both = List(2) { bench.scope.async { notices.showNews() } }
        both.forEach { it.await() }
        assertEquals(1, board.added)
        assertTrue(bench.relays.last().isClosed)
    }

    /** A machine is slow to answer, and meanwhile the user sees to the notice on the computer. */
    @Test
    fun oldNewsDoesNotBringBackWhatIsOver() = test {
        tell(withdrawn = listOf("approval:1"))
        val usual = mac.reply
        var slow: Message.Request? = null
        mac.reply = {
            if (slow == null && it is Message.Request) {
                slow = it
                emptyList()
            } else usual(it)
        }
        val push = bench.scope.async { notices.showNews() }
        until { slow != null }
        bench.phone.isOnScreen = true
        val opening = bench.scope.async { notices.tidyUp() }
        delay(300.milliseconds)
        val old = JSONObject().put("notices", JSONArray(listOf(notice("approval:1")))).put("withdrawn", JSONArray())
        val answer = Message.Part(old.toString().encodeToByteArray())
        mac.say(Message.Response(requireNotNull(slow).id, 200, emptyMap(), answer), bench.relays.last())
        push.await()
        opening.await()
        assertTrue(board.all.isEmpty())
    }

    @Test
    fun openingTheAppTidiesUp() = test {
        tell(notice("approval:1"), notice("approval:2"))
        notices.showNews()
        board.addUnnamed()
        tell(notice("approval:3"), withdrawn = listOf("approval:2"))
        bench.phone.isOnScreen = true
        notices.visible = Notices.VisibleChat(mac.id, CHAT)
        notices.tidyUp()
        assertTrue(board.all.isEmpty())
        assertFalse(board.hasUnnamed)
        // The third still has to be shown, if the user leaves without seeing to it.
        assertEquals(listOf(emptyList(), listOf("approval:2")), told.last())
    }

    @Test
    fun theNoticesOfAnUnpairedMachineGo() = test {
        tell(notice("approval:1"))
        notices.showNews()
        notices.arrange()
        assertEquals(1, board.all.size)
        bench.phone.unpair(bench.machines.all.single())
        notices.arrange()
        assertTrue(board.all.isEmpty())
    }

    @Test
    fun theUserIsAskedOnceWhereAndroidAsks() = test {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        settings.edit().clear().commit()
        var asked = 0
        notices.onAsk = { asked += 1 }
        val mayAsk = notices.permission == Notices.Permission.Undetermined
        // Before Android 13 nobody is.
        assertEquals(Build.VERSION.SDK_INT >= 33, mayAsk)
        val answers = List(2) { bench.scope.async { notices.request() } }
        if (mayAsk) {
            until { asked == 1 }
            notices.setAnswered()
        }
        val answer = if (mayAsk) Notices.Permission.Denied else Notices.Permission.Granted
        assertEquals(listOf(answer, answer), answers.map { it.await() })
        notices.request()
        assertEquals(if (mayAsk) 1 else 0, asked)
        settings.edit().clear().commit()
    }

    private companion object {
        const val CHAT = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
        const val OTHER = "01BX5ZZKBKACTAV9WEVGEMMVRZ"
    }
}

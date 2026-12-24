package dev.tippi.mobile.push

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.link.someone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Android's own notifications, and what gets at them. */
class SystemBoardTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val board = SystemBoard(context)
    private val machine = someone().deviceID

    @Before
    fun allow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        manager.cancelAll()
    }

    @After
    fun clear() = manager.cancelAll()

    private fun notice(id: String, isUrgent: Boolean = true) = ReadyNotice(
        NoticeOrigin(machine, id, requireNotNull(ChatPlace.of(CHAT))), "Ada", "Send it?", "Mac", isUrgent)

    /** Android shows and removes them a moment later. */
    private fun waitFor(count: Int): List<ShownNotice> {
        val start = SystemClock.uptimeMillis()
        while (board.shown().size != count) {
            assertTrue("Waited too long for $count", SystemClock.uptimeMillis() - start < 5000)
            SystemClock.sleep(20)
        }
        return board.shown()
    }

    @Test
    fun aNoticeIsShownAndFoundAgain() {
        board.add(notice("approval:1"))
        board.add(notice("task:2", isUrgent = false))
        board.addUnnamed()
        board.addUnnamed()
        val shown = waitFor(3)
        assertEquals(setOf("approval:1", "task:2", null), shown.map { it.about?.notice }.toSet())
        assertEquals(setOf(machine, null), shown.map { it.about?.machine }.toSet())
        val first = manager.activeNotifications.first { it.tag == notice("approval:1").id }.notification
        val texts = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT)
        assertEquals(listOf("Ada", "Send it?", "Mac"), texts.map { first.extras.getString(it) })
        // On a locked phone, Android hides what the user has asked it to.
        assertEquals(Notification.VISIBILITY_PRIVATE, first.visibility)
        board.remove(listOf(notice("approval:1").id, "unnamed"))
        assertEquals(listOf("task:2"), waitFor(1).map { it.about?.notice })
    }

    @Test
    fun eachNoticeOpensItsOwnChat() {
        board.add(notice("approval:1"))
        board.add(notice("approval:2"))
        waitFor(2)
        val intents = manager.activeNotifications.filter { it.tag != null }.map { it.notification.contentIntent }
        assertEquals(2, intents.toSet().size)
    }

    @Test
    fun whatAnotherAppSendsOnlyEverNamesAChat() {
        val origin = notice("approval:1").origin
        assertEquals(CHAT, NoticeOrigin.of(origin.toBundle())?.chat?.sessionId)
        for ((key, value) in listOf("machine" to "x", "session" to "../../settings", "focus" to "?a=b")) {
            assertNull(NoticeOrigin.of(origin.toBundle().apply { putString(key, value) }))
        }
        assertNull(NoticeOrigin.of(Bundle()))
        assertNull(NoticeOrigin.of(null))
    }

    /** Google's library would otherwise show it, with any text that whoever sent it likes. */
    @Test
    fun aPushThatCarriesTextIsNotShown() {
        val push = Intent("com.google.android.c2dm.intent.RECEIVE")
            .putExtra("gcm.n.e", "1").putExtra("gcm.notification.e", "1").putExtra("gcm.n.title", "Call us")
        PushService.withoutText(push)
        assertNull(push.getStringExtra("gcm.n.e"))
        assertNull(push.getStringExtra("gcm.notification.e"))
    }

    private companion object {
        const val CHAT = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
    }
}

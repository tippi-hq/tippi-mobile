package dev.tippi.mobile

import android.content.Intent
import android.content.pm.ShortcutManager
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import dev.tippi.mobile.files.FakeScreen
import dev.tippi.mobile.files.PickedFiles
import dev.tippi.mobile.files.SharedInbox
import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.FakeRelay
import dev.tippi.mobile.machines.LockedFile
import dev.tippi.mobile.machines.Message
import dev.tippi.mobile.machines.PhoneBench
import dev.tippi.mobile.push.ChatPlace
import dev.tippi.mobile.push.FakeBoard
import dev.tippi.mobile.push.NoticeOrigin
import dev.tippi.mobile.push.Notices
import dev.tippi.mobile.push.ReadyNotice
import dev.tippi.mobile.push.notices
import dev.tippi.mobile.web.FakeWebUI
import dev.tippi.mobile.web.SavedUI
import dev.tippi.mobile.web.WebStorage
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * The whole app, with a pretend relay and machine. Without Compose's own test rule, because that runs
 * effects on a thread where a web view can't be used.
 */
class RootViewTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val file = context.noBackupFilesDir.resolve("test phone")
    private val scope = MainScope()
    private val picked = PickedFiles(context.cacheDir.resolve("test files"))
    private val inbox = SharedInbox(context, scope, picked)
    private val mac = FakeMachine()
    private val board = FakeBoard()
    private lateinit var bench: PhoneBench
    private lateinit var notices: Notices
    private lateinit var app: ActivityScenario<MainActivity>
    private var wantsMachines by mutableStateOf(false)

    @Before
    fun open() {
        assumeTrue("The web view is too old", WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))
        file.delete()
        app = ActivityScenario.launch(MainActivity::class.java)
        app.onActivity { activity ->
            bench = PhoneBench(scope, LockedFile(file))
            bench.serve(mac)
            FakeWebUI(HTML, emptyMap()).serve(mac)
            bench.phone.isOnScreen = true
            notices = bench.notices(board)
            activity.setContent {
                RootView(bench.phone, notices, FakeScreen(), picked, inbox, wantsMachines, oldestWebView = 0) {
                    wantsMachines = false
                }
            }
        }
    }

    @After
    fun close() {
        // Skipped before it was opened.
        if (!::app.isInitialized) return
        app.close()
        instrumentation.runOnMainSync { scope.cancel() }
        file.delete()
        context.filesDir.resolve("web").deleteRecursively()
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val start = SystemClock.uptimeMillis()
        while (!condition()) {
            assertTrue("Waited too long: $what", SystemClock.uptimeMillis() - start < 15_000)
            SystemClock.sleep(20)
        }
    }

    private fun <T> onActivity(read: (MainActivity) -> T): T? {
        var value: T? = null
        app.onActivity { value = read(it) }
        return value
    }

    /** Compose has no search of its own for this. */
    private fun AccessibilityNodeInfo.find(text: String): AccessibilityNodeInfo? =
        if (this.text?.toString() == text) this
        else (0 until childCount).firstNotNullOfOrNull { getChild(it)?.find(text) }

    private fun find(text: String) = instrumentation.uiAutomation.rootInActiveWindow?.find(text)

    private fun see(text: String) = waitUntil(text) { find(text) != null }

    private fun tap(text: String) = waitUntil("tap $text") {
        generateSequence(find(text)) { it.parent }.firstOrNull { it.isClickable }
            ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun back() = app.onActivity { it.onBackPressedDispatcher.onBackPressed() }

    private fun pair() = app.onActivity { bench.phone.pair(mac.code()) }

    private fun View.webView(): WebView? = when (this) {
        is WebView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).webView() }
        else -> null
    }

    private fun seePage() = waitUntil("the page") { js("document.title") == "\"page\"" }

    private fun js(code: String): String? {
        var answer: String? = null
        val isThere = onActivity { activity ->
            activity.window.decorView.webView()?.evaluateJavascript(code) { answer = it } != null
        }
        val start = SystemClock.uptimeMillis()
        // It never answers if another page takes its place at that moment.
        while (isThere == true && answer == null && SystemClock.uptimeMillis() - start < 2000) SystemClock.sleep(5)
        return answer
    }

    private fun tapThePage() {
        val place = IntArray(2)
        app.onActivity { it.window.decorView.webView()?.getLocationOnScreen(place) }
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 300f, place[1] + 300f, 0)
            instrumentation.sendPointerSync(event)
            event.recycle()
        }
    }

    private fun mayGoBack() = onActivity { it.onBackPressedDispatcher.hasEnabledCallbacks() } == true

    private fun lists() = mac.received.count { it is Message.Request && it.path == SavedUI.LIST_PATH }

    @Test
    fun afterPairingThePageOpensAndLeadsToTheMachines() {
        pair()
        seePage()
        js("tippiPhone.postMessage('{\"type\":\"machines\"}')")
        see("Open now")
        tap("Mac or server")
        seePage()
    }

    /** Its files may take seconds to come the first time, and nobody should look at a blank page for that long. */
    @Test
    fun theAppSaysThatItConnectsUntilThereIsSomethingToSee() {
        FakeWebUI("<title>page</title><body>", emptyMap()).serve(mac)
        pair()
        seePage()
        SystemClock.sleep(500)
        see("Connecting to Mac or server…")
        js("onpointerdown = () => { document.title = 'tapped' }")
        tapThePage()
        SystemClock.sleep(500)
        assertEquals("\"page\"", js("document.title"))
        js("document.body.append('Hello')")
        val start = SystemClock.uptimeMillis()
        waitUntil("the page alone") { find("Connecting to Mac or server…") == null }
        // Sooner than when the app stops waiting for it.
        assertTrue(SystemClock.uptimeMillis() - start < 5_000)
    }

    @Test
    fun tryingAgainGoesOnBehindTheListOfMachines() {
        val usual = mac.reply
        mac.reply = {
            if (it is Message.Request) listOf(Message.Response(it.id, 500, emptyMap(), Message.Part())) else emptyList()
        }
        pair()
        see("No answer from Mac or server")
        mac.reply = { emptyList() }
        tap("Try again")
        tap("Paired machines")
        see("Open now")
        back()
        see("Connecting to Mac or server…")
        app.onActivity { bench.phone.isOnScreen = false }
        see("Can't reach Mac or server")
        mac.reply = usual
        app.onActivity { bench.phone.isOnScreen = true }
        tap("Try again")
        seePage()
    }

    /** A page may never open the list, or never open at all. */
    @Test
    fun theMachinesCanBeReachedWithoutThePage() {
        mac.reply = { emptyList() }
        pair()
        see("Connecting to Mac or server…")
        tap("Paired machines")
        see("Open now")
        back()
        see("Connecting to Mac or server…")
        instrumentation.runOnMainSync { wantsMachines = true }
        see("Open now")
        assertFalse(wantsMachines)
    }

    @Test
    fun backGoesBackInThePage() {
        pair()
        seePage()
        // Chromium skips screens that the user did nothing to get to.
        js("onclick = () => location.pathname == '/' && history.pushState(0, '', '/chat/1')")
        waitUntil("the way back") {
            // One that comes before the page is painted is ignored.
            tapThePage()
            mayGoBack()
        }
        back()
        waitUntil("the first screen") { js("location.pathname") == "\"/\"" }
        // There is nothing left to go back to, so the next one leaves the app.
        waitUntil("the way out") { !mayGoBack() }
    }

    @Test
    fun thePageIsNeverUnderTheSystemBarsUnlessItKnows() {
        pair()
        seePage()
        val place = IntArray(2)
        var bar = 0
        app.onActivity {
            it.window.decorView.webView()?.getLocationInWindow(place)
            @Suppress("DEPRECATION")
            bar = it.window.decorView.rootWindowInsets.systemWindowInsetTop
        }
        val density = context.resources.displayMetrics.density
        val inset = js("getComputedStyle(document.getElementById('top')).paddingTop").orEmpty()
            .filter { it.isDigit() || it == '.' }.toFloat() * density
        assertTrue("$bar", bar > 0)
        assertEquals(bar.toFloat(), place[1] + inset, 2f)
    }

    @Test
    fun theKeyboardMakesThePageSmaller() {
        pair()
        seePage()
        val whole = js("innerHeight")?.toInt() ?: 0
        js("document.body.innerHTML = '<input style=\"position: fixed; inset: 0; width: 100%; height: 100%\">'")
        waitUntil("the keyboard") {
            tapThePage()
            SystemClock.sleep(500)
            (js("innerHeight")?.toInt() ?: whole) < whole * 0.8
        }
    }

    @Test
    fun backOnScreenThePageLooksForANewerVersion() {
        pair()
        seePage()
        waitUntil("the first update") { lists() == 2 }
        app.moveToState(Lifecycle.State.CREATED)
        app.moveToState(Lifecycle.State.RESUMED)
        waitUntil("another update") { lists() == 3 }
    }

    @Test
    fun unpairingDeletesWhatThePageLeft() {
        pair()
        seePage()
        val folder = WebStorage(context.filesDir.resolve("web"), context).folder(mac.id)
        assertTrue(folder.exists())
        app.onActivity { bench.phone.unpair(bench.machines.all.first()) }
        see("Pair with your Mac or server")
        waitUntil("the deleting") { !folder.exists() }
    }

    @Test
    fun unpairingTakesBackItsNotificationsAtOnce() {
        val chat = requireNotNull(ChatPlace.of("01ARZ3NDEKTSV4RRFFQ69G5FAV"))
        pair()
        seePage()
        app.onActivity {
            board.add(ReadyNotice(NoticeOrigin(mac.id, "approval:1", chat), "Ada", "Send it?", null, true))
            bench.phone.unpair(bench.machines.all.first())
        }
        waitUntil("the taking back") { board.all.isEmpty() }
    }

    @Test
    fun onceTheScreenIsGoneNoChatIsInView() {
        pair()
        seePage()
        app.onActivity { notices.visible = Notices.VisibleChat(mac.id, "01ARZ3NDEKTSV4RRFFQ69G5FAV") }
        app.moveToState(Lifecycle.State.DESTROYED)
        waitUntil("the forgetting") { notices.visible == null }
    }

    @Test
    fun whatAnEarlierRunLeftIsDeletedAtTheStart() {
        val left = context.filesDir.resolve("web/left")
        assertTrue(left.mkdirs())
        app.onActivity {
            it.setContent { RootView(bench.phone, notices, FakeScreen(), picked, inbox, false, oldestWebView = 0) {} }
        }
        waitUntil("the deleting") { !left.exists() }
    }

    @Test
    fun aTappedNotificationOpensItsChat() {
        pair()
        seePage()
        val chat = requireNotNull(ChatPlace.of("01ARZ3NDEKTSV4RRFFQ69G5FAV"))
        app.onActivity { wantsMachines = true }
        see("Open now")
        app.onActivity { notices.wanted = NoticeOrigin(mac.id, "approval:1", chat) }
        waitUntil("the chat") { js("location.pathname") == "\"${chat.path}\"" }
        assertNull(notices.wanted)
        assertEquals(Notices.VisibleChat(mac.id, chat.sessionId), notices.visible)
        // Of a machine that has been unpaired since.
        app.onActivity { notices.wanted = NoticeOrigin(FakeRelay.stranger, "approval:1", chat) }
        waitUntil("the giving up") { notices.wanted == null }
    }

    @Test
    fun theIconsMenuOpensTheApp() {
        val shortcut = context.getSystemService(ShortcutManager::class.java).manifestShortcuts.single()
        assertEquals("Paired machines", shortcut.shortLabel)
        // The app hears it even while it runs. Without a machine there is no list to show.
        val intent = Intent("dev.tippi.mobile.MACHINES").setClass(context, MainActivity::class.java)
        app.onActivity { it.startActivity(intent) }
        see("Pair with your Mac or server")
    }

    private companion object {
        const val HTML = """<title>page</title><meta name="viewport"
            content="width=device-width, viewport-fit=cover"><body style="min-height: 100vh">
            <div id="top" style="padding-top: env(safe-area-inset-top)"></div>Page"""
    }
}

package dev.tippi.mobile.web

import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.FakeRelay
import dev.tippi.mobile.link.base64URL
import dev.tippi.mobile.link.until
import dev.tippi.mobile.machines.Message
import dev.tippi.mobile.machines.PhoneBench
import dev.tippi.mobile.machines.base64
import dev.tippi.mobile.machines.fromBase64
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** A real web view that shows a machine's page. */
class MachinePageTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val root = context.cacheDir.resolve("test web")
    private val storage = WebStorage(root, context)

    private class Opened(val bench: PhoneBench, val mac: FakeMachine, val page: MachinePage) {
        val paths get() = mac.received.filterIsInstance<Message.Request>().map { it.path }
        val cancelled get() = mac.received.count { it is Message.Cancel }

        suspend fun raw(code: String): String = suspendCancellableCoroutine { waiting ->
            requireNotNull(page.view).evaluateJavascript(code) { waiting.resume(it) }
        }

        /** Runs an expression that may have to be waited for. Errors come back as text. */
        suspend fun js(expression: String): Any? {
            raw("window.done = null; (async () => ($expression))()" +
                ".then((v) => v ?? null, String).then((value) => { done = { value } }); 0")
            while (true) {
                val done = raw("done")
                if (done != "null") return JSONObject(done).get("value").takeIf { it != JSONObject.NULL }
                delay(10.milliseconds)
            }
        }

        suspend fun heard(count: Int): JSONArray {
            while (true) {
                val all = js("heard")
                if (all is JSONArray && all.length() >= count) return all
                delay(20.milliseconds)
            }
        }

        suspend fun isShown() = raw("document.title") == "\"page\""

        /** Loads the page anew. The old one is still there for a moment. */
        suspend fun reload() {
            raw("window.isOld = true")
            page.view?.reload()
            while (raw("window.isOld") == "true") delay(20.milliseconds)
            untilShown()
        }

        suspend fun untilShown() {
            while (!isShown()) delay(20.milliseconds)
        }
    }

    @Before
    fun checkTheWebView() =
        assumeTrue("The web view is too old", WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))

    @After
    fun delete() {
        root.deleteRecursively()
    }

    /** Paired, connected and with the page open. */
    private fun test(work: suspend Opened.() -> Unit) = PhoneBench.test { bench ->
        val mac = FakeMachine()
        bench.serve(mac)
        FakeWebUI(HTML, answers(mac.id)).serve(mac)
        bench.phone.isOnScreen = true
        bench.pair(mac.code())
        val page = MachinePage(mac.id, bench.phone, storage, context)
        try {
            page.open()
            assertEquals(MachinePage.State.Open, page.state)
            Opened(bench, mac, page).apply { untilShown() }.work()
        } finally {
            page.close()
        }
    }

    @Test
    fun thePageUsesTheEnginesAPI() = test {
        val id = ByteArray(16) { 2 }.base64URL
        js("ask({ type: 'request', id: '$id', method: 'GET', path: '/v1/x?y=1' })")
        val heard = heard(3).let { all -> List(3) { all.getJSONObject(it) } }
        assertEquals(listOf("response", "part", "part"), heard.map { it["type"] })
        assertTrue(heard.all { it["id"] == id })
        assertEquals(200, heard[0]["status"])
        assertEquals("änswer".encodeToByteArray().base64, heard[1]["body"])
        assertFalse(heard[2].has("more"))
    }

    @Test
    fun thePageHearsThatARequestIsTooLarge() = test {
        val id = ByteArray(16) { 4 }.base64URL
        js("ask({ type: 'request', id: '$id', method: 'POST', path: '/v1/x', body: 'AAAA'.repeat(400000) })")
        val heard = heard(1).getJSONObject(0)
        assertEquals(listOf(id, 413), listOf(heard["id"], heard["status"]))
        assertFalse(heard.has("more"))
        assertTrue(JSONObject(heard.getString("body").fromBase64()?.decodeToString().orEmpty()).has("error"))
    }

    @Test
    fun filesHaveTheirPolicyAndImagesComeFromTheMachine() = test {
        assertEquals(
            FakeWebUI.POLICY, js("(await fetch('/')).headers.get('content-security-policy')"))
        assertEquals("nosniff no-store", js("fetch('/').then(({ headers }) => " +
            "headers.get('x-content-type-options') + ' ' + headers.get('cache-control'))"))
        assertEquals("text/html", js("(await fetch('/')).headers.get('content-type')"))
        assertEquals(404, js("(await fetch('/missing.js')).status"))
        assertEquals("änswer", js("(await fetch('/v1/x?y=1')).text()"))
        assertEquals(500, js("(await fetch('/v1/broken')).status"))
        // The web view would throw on a status like these.
        for (path in listOf("moved", "strange")) assertEquals(502, js("(await fetch('/v1/$path')).status"))
        assertEquals(404, js("(await fetch('/v1/x?y=1', { method: 'POST' })).status"))
    }

    /** The web view skips to the start of a range by itself, but the machine has already done so. */
    @Test
    fun aRangeArrivesAsTheMachineSentIt() = test {
        val answer = js("fetch('/v1/range', { headers: { range: 'bytes=2-' } })" +
            ".then(async (answer) => answer.status + await answer.text())")
        assertEquals("206nswer", answer)
        val asked = mac.received.filterIsInstance<Message.Request>().last()
        assertEquals(mapOf("range" to "bytes=2-"), asked.headers)
        assertEquals("200" + HTML, js("fetch('/', { headers: { range: 'bytes=2-' } })" +
            ".then(async (answer) => answer.status + await answer.text())"))
    }

    @Test
    fun eachLoadGetsItsOwnAnswerWhateverElseIsWaiting() = test {
        js("void [1, 2, 3].map(() => fetch('/v1/slow').catch(() => 0))")
        until { paths.count { it == "/v1/slow" } == 3 }
        js("void (window.stop = new AbortController(), fetch('/v1/late', stop).catch(() => 0))")
        until { "/v1/late" in paths }
        js("stop.abort()")
        val all = js("Promise.all(['/v1/a', '/v1/b', '/v1/c'].map(async (path) => (await fetch(path)).text()))")
        assertEquals("""["a","b","c"]""", all.toString())
    }

    /** An artifact is a page that an agent wrote, so its frame must never act as the user. */
    @Test
    fun aFrameCannotUseTheBridge() {
        for (kind in listOf("srcdoc", "sandbox", "live", "data")) test {
            val html = attack(kind, mac.id)
            val source = when (kind) {
                "live" -> "frame.src = '/v1/live'"
                "data" -> "frame.src = 'data:text/html;base64,${html.encodeToByteArray().base64}'"
                else -> "frame.srcdoc = ${JSONObject.quote(html).replace("</", "<\\/")}"
            }
            raw("""
                { const frame = document.createElement('iframe');
                if ('$kind' === 'sandbox') frame.sandbox = 'allow-scripts';
                $source;
                document.body.append(frame); }
            """)
            // The engine's own header puts it on an origin of its own, without the page's help.
            val title = if (kind == "srcdoc") "page" else "none"
            assertEquals("$kind reached $title, read nothing", heard(1)[0])
            delay(200.milliseconds)
            assertFalse(kind, "/v1/stolen" in paths)
        }
    }

    @Test
    fun aFrameNeverShowsAWebsite() = test {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { website ->
            website.soTimeout = 1000
            raw("{ const frame = document.createElement('iframe');" +
                "frame.src = 'http://localhost:${website.localPort}/'; document.body.append(frame); }")
            withContext(Dispatchers.IO) {
                assertThrows(SocketTimeoutException::class.java) { website.accept() }
            }
        }
    }

    /** They hold a machine's ID, and looking one up would tell it to the network. */
    @Test
    fun noMadeUpAddressReachesTheNetwork() = test {
        val view = requireNotNull(page.view)
        fun answer(address: String) = view.webViewClient.shouldInterceptRequest(view, ForAnImage(address))
        val own = WebStorage.name(mac.id)
        for (address in listOf("http://$own/", "https://$own:444/", "https://${WebStorage.name(FakeRelay.stranger)}/")) {
            assertEquals(address, 404, answer(address)?.statusCode)
        }
        // This is for the page's policy to decide.
        assertNull(answer("https://example.com/a.png"))
    }

    private class ForAnImage(private val address: String) : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(address)
        override fun isForMainFrame() = false
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = mapOf("Accept" to "image/*")
    }

    @Test
    fun nothingElseTakesThePagesPlace() = test {
        val places = listOf(
            "https://example.com/", "/v1/live", "tippi-app://other/", "data:text/html,x",
            "https://${WebStorage.name(FakeRelay.stranger)}/", "http://${WebStorage.name(mac.id)}/",
            "https://${WebStorage.name(mac.id)}:444/")
        val outside = monitor()
        for (address in places) {
            raw("void (location.href = '$address')")
            delay(300.milliseconds)
            assertEquals(address, page.address, page.view?.url)
            assertTrue(address, isShown())
        }
        // `shouldOverrideUrlLoading` doesn't hear of these.
        for (address in listOf("https://example.com/", "/v1/live", "/")) {
            raw("{ const form = document.createElement('form'); form.method = 'POST'; form.action = '$address';" +
                "document.body.append(form); form.submit(); }")
            delay(300.milliseconds)
            assertEquals(address, page.address, page.view?.url)
            assertTrue(address, isShown())
        }
        assertFalse("/v1/live" in paths)
        // None of it was a tap.
        assertEquals(0, outside.hits)
        instrumentation.removeMonitor(outside)
    }

    @Test
    fun aTappedLinkOpensInTheBrowser() = test {
        val view = requireNotNull(page.view)
        view.layout(0, 0, 1000, 1000)
        for ((address, opens) in listOf(
            "https://example.com/" to 1, "mailto:a@example.com" to 1, "intent://x#Intent;scheme=https;end" to 0,
            "tippi://pair" to 0, "/v1/live" to 0,
            "https://${WebStorage.name(FakeRelay.stranger)}/" to 0,
        )) {
            val outside = monitor()
            raw("{ document.body.innerHTML = '<a style=\"position:fixed;inset:0\" href=\"$address\">x</a>'; }")
            view.tapUntil(this) { outside.hits > 0 }
            assertEquals(address, opens, outside.hits)
            instrumentation.removeMonitor(outside)
        }
    }

    private suspend fun View.tapUntil(opened: Opened, done: () -> Boolean) {
        opened.raw("window.taps = 0; document.addEventListener('click', () => taps++, { once: true }); 0")
        val start = SystemClock.uptimeMillis()
        delay(100.milliseconds)
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 200f, 200f, 0)
            dispatchTouchEvent(event)
            event.recycle()
            delay(50.milliseconds)
        }
        while (opened.raw("taps") == "0") delay(20.milliseconds)
        repeat(30) { if (!done()) delay(10.milliseconds) }
    }

    /** Counts whatever would open outside the app, and keeps it from opening. */
    private fun monitor(): Instrumentation.ActivityMonitor {
        val all = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent) = Instrumentation.ActivityResult(0, null)
        }
        instrumentation.addMonitor(all)
        return all
    }

    @Test
    fun backOnScreenItTriesAgainOrLooksForANewerVersion() = test {
        // Nothing saved, and the machine can't be asked.
        bench.phone.isOnScreen = false
        val new = MachinePage(mac.id, bench.phone, WebStorage(root.resolve("other"), context), context)
        new.open()
        assertEquals(MachinePage.State.Unreachable, new.state)
        bench.phone.isOnScreen = true
        new.refresh()
        assertEquals(MachinePage.State.Open, new.state)
        val asked = paths.count { it == SavedUI.LIST_PATH }
        new.refresh()
        assertEquals(MachinePage.State.Open, new.state)
        assertEquals(asked + 1, paths.count { it == SavedUI.LIST_PATH })
        new.close()
    }

    @Test
    fun anUpdateWaitsUntilThePageHasItsOwnFiles() = PhoneBench.test { bench ->
        val mac = FakeMachine()
        bench.serve(mac)
        FakeWebUI("$HTML<img src='/v1/slow'>", emptyMap()).serve(mac)
        bench.phone.isOnScreen = true
        bench.pair(mac.code())
        val page = MachinePage(mac.id, bench.phone, storage, context)
        coroutineScope {
            val opening = launch { page.open() }
            fun asked(path: String) = mac.received.filterIsInstance<Message.Request>().filter { it.path == path }
            until { asked("/v1/slow").isNotEmpty() }
            delay(300.milliseconds)
            assertEquals(1, asked(SavedUI.LIST_PATH).size)
            val image = Message.Response(asked("/v1/slow").single().id, 404, emptyMap(), Message.Part())
            mac.say(image, bench.relays.last())
            until { asked(SavedUI.LIST_PATH).size == 2 }
            opening.join()
        }
        page.close()
    }

    @Test
    fun aPageThatCannotBeReadIsNoEmptyScreen() = test {
        val folder = storage.folder(mac.id)
        folder.resolve("files").deleteRecursively()
        bench.phone.isOnScreen = false
        page.view?.reload()
        until { page.state == MachinePage.State.Unreachable }
    }

    @Test
    fun leavingThePageEndsWhatItWaitedFor() = test {
        js("ask({ type: 'request', id: '${ByteArray(16) { 3 }.base64URL}', method: 'GET', path: '/v1/slow' })")
        until { "/v1/slow" in paths }
        reload()
        until { cancelled == 1 }
        // What the new page asks for is not mistaken for the old one's.
        js("ask({ type: 'request', id: '${ByteArray(16) { 3 }.base64URL}', method: 'GET', path: '/v1/x?y=1' })")
        heard(3)
        js("void fetch('/v1/late')")
        until { "/v1/late" in paths }
        page.close()
        until { cancelled == 2 }
    }

    @Test
    fun thePageCanOpenTheListOfMachines() = test {
        var opened = 0
        page.onMachines = { opened += 1 }
        js("ask({ type: 'machines' })")
        until { opened == 1 }
    }

    @Test
    fun aPageThatCrashesOpensAgain() = test {
        val old = page.view
        old?.loadUrl("chrome://crash")
        until { page.view.let { it != null && it !== old } }
        untilShown()
    }

    @Test
    fun theWebViewGivesThePageNothingItDoesNotNeed() = test {
        val settings = requireNotNull(page.view).settings
        assertFalse(settings.allowFileAccess)
        assertFalse(settings.allowContentAccess)
        assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, settings.mixedContentMode)
        assertFalse(CookieManager.getInstance().acceptCookie())
        assertTrue(ServiceWorkerController.getInstance().serviceWorkerWebSettings.blockNetworkLoads)
        assertEquals("", js("document.cookie = 'a=1', document.cookie"))
        assertEquals(true, js("isSecureContext"))
    }

    @Test
    fun whatIsLeftOfAnUnpairedMachineIsDeleted() = test {
        val stores = "localStorage.x + (await indexedDB.databases()).map(({ name }) => name) + await caches.keys()"
        js("caches.open('c').then(() => new Promise((done) => {" +
            "localStorage.x = 1; indexedDB.open('db').onsuccess = () => done() }))")
        assertEquals("1dbc", js(stores))
        val other = storage.folder(FakeRelay.stranger)
        assertTrue(other.mkdirs())
        storage.deleteAll(besides = listOf(mac.id))
        assertFalse(other.exists())
        assertTrue(storage.folder(mac.id).exists())
        assertEquals("1dbc", js(stores))

        page.close()
        storage.deleteAll(besides = emptyList())
        assertFalse(storage.folder(mac.id).exists())
        page.open()
        untilShown()
        assertEquals("undefined", js(stores))
    }

    private companion object {
        fun answers(machine: DeviceID) = mapOf(
            "/v1/x?y=1" to FakeWebUI.Answer("änswer", "text/plain; charset=utf-8"),
            "/v1/range" to FakeWebUI.Answer("nswer", status = 206),
            "/v1/broken" to FakeWebUI.Answer("", status = 500),
            "/v1/moved" to FakeWebUI.Answer("", status = 302),
            "/v1/strange" to FakeWebUI.Answer("", status = 99999),
            "/v1/a" to FakeWebUI.Answer("a"), "/v1/b" to FakeWebUI.Answer("b"),
            "/v1/c" to FakeWebUI.Answer("c"), "/v1/secret" to FakeWebUI.Answer("secret"),
            // A page that an agent wrote, as the engine serves it.
            "/v1/live" to FakeWebUI.Answer(attack("live", machine), "text/html", policy = "sandbox allow-scripts"))

        const val HTML = """<title>page</title><body><script>
            const heard = [];
            const ask = (message) => tippiPhone.postMessage(JSON.stringify(message));
            tippiPhone.onmessage = ({ data }) => heard.push(JSON.parse(data));
            addEventListener('message', ({ data }) => heard.push(data));
            </script>"""

        /** Tries every way to the bridge and to the machine's answers, then says how far it got. */
        fun attack(name: String, machine: DeviceID): String {
            val request = """{"type":"request","id":"AQEBAQEBAQEBAQEBAQEBAQ","method":"GET","path":"/v1/stolen"}"""
            return """
                <script>
                const text = '$request';
                try { window.tippiPhone.postMessage(text) } catch {}
                if ('$name' !== 'srcdoc') try { parent.tippiPhone.postMessage(text) } catch {}
                let origin = 'none';
                try { origin = parent.document.title } catch {}
                (async () => {
                  let read = 'nothing';
                  const secret = 'https://${WebStorage.name(machine)}/v1/secret';
                  if (origin === 'none') try { read = await (await fetch(secret)).text() } catch {}
                  parent.postMessage('$name reached ' + origin + ', read ' + read, '*');
                })();
                </script>
            """
        }
    }
}

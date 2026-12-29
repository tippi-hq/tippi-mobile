package dev.tippi.mobile.web

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.tippi.mobile.files.FileScreen
import dev.tippi.mobile.files.PageFiles
import dev.tippi.mobile.files.PickedFiles
import dev.tippi.mobile.files.SharedInbox
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.machines.Answer
import dev.tippi.mobile.machines.Phone
import dev.tippi.mobile.machines.download
import dev.tippi.mobile.push.ChatPlace
import dev.tippi.mobile.push.Notices
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One machine's web UI, running in a web view. It reaches that machine and no other. */
class MachinePage(
    val machine: DeviceID, private val phone: Phone, private val notices: Notices, storage: WebStorage,
    private val context: Context, screen: FileScreen, picked: PickedFiles, private val inbox: SharedInbox,
    private val oldestWebView: Int = OLDEST_WEB_VIEW, private val drawingLimit: Duration = 15.seconds,
    patience: Duration = 45.seconds,
) {
    enum class State {
        Opening,
        Open,

        /** There is no copy yet, and the machine can't be reached. */
        Unreachable,

        /** There is no copy yet, and the machine gives none. An old tippi can pair, and knows of no more. */
        Unanswered,

        /** The phone's web view is too old for the web UI, or to tell the page from a frame in it. */
        NeedsWebView,
    }

    var state by mutableStateOf(State.Opening)
        private set

    /** Whether the open page shows anything yet. The first time, its files still have to come from the machine. */
    var hasDrawn by mutableStateOf(false)
        private set

    /** Null until the page opens. */
    var view by mutableStateOf<WebView?>(null)
        private set

    /**
     * Whether this version of the web view tells the page where the system bars are. Before, the page would
     * be under them.
     */
    val knowsEdges get() = webViewVersion >= FIRST_WITH_EDGES

    /** 0 if there is no web view at all. */
    private val webViewVersion
        get() = WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.')?.toIntOrNull() ?: 0

    /** Whether the page has a screen to go back to. */
    var canGoBack by mutableStateOf(false)
        private set
    var onMachines: () -> Unit = {}

    /** Called with the ID of the chat on screen, or null on any other of the page's screens. */
    var onChat: (String?) -> Unit = {}

    /** Where the page opens. */
    private var start = "/"

    private val host = storage.host(machine)
    val address = "https://$host/"
    private val scope = MainScope()

    /** The files on their way to the phone's own apps. */
    private val errands = MainScope()
    private val saved = SavedUI(storage.folder(machine)) { path ->
        withContext(Dispatchers.Main) { phone.download(path, machine, patience) }
    }
    private val loads = PageLoads(scope, machine, phone, saved, picked)
    private val files = PageFiles(context, machine, phone, screen, picked, inbox)

    /** Says something to the page as it is now, once that has said something. */
    private var tell: (String) -> Unit = {}
    private val onShared = { tell(SHARED) }
    private var isLoading = false
    private var isUpdating = false
    private var drawing: Job? = null

    /** The page's own requests over the bridge: its IDs, and those on the link. */
    private val requests = mutableMapOf<String, String>()

    /** Opens the page, from the saved copy if there is one. Then looks for a newer version. */
    suspend fun open() {
        inbox.onChange = onShared
        // The feature can only be looked for if there is a web view.
        if (webViewVersion < maxOf(oldestWebView, 1) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        ) {
            state = State.NeedsWebView
            return
        }
        state = State.Opening
        try {
            loads.version = saved.open()
        } catch (failure: LinkException) {
            val isThere = failure.error == LinkError.Timeout || failure.error == LinkError.Refused
            state = if (isThere) State.Unanswered else State.Unreachable
            return
        }
        hasDrawn = false
        load(start)
        drawing?.cancel()
        drawing = scope.launch {
            while (isLoading) delay(100.milliseconds)
            // A blank page is better than none, should the web view never say that it drew something.
            delay(drawingLimit)
            hasDrawn = true
        }
        start = "/"
        state = State.Open
        update()
    }

    /** Shows a chat, now or as soon as the page opens. It only goes there, as following a link would. */
    fun show(chat: ChatPlace) {
        if (state == State.Open) load(chat.path) else start = chat.path
    }

    /** Opens the page after all, whatever becomes of the screen that this was asked on. */
    fun retry() {
        scope.launch { open() }
    }

    /** Tries again, or looks for a newer version, when the app is back on screen. */
    suspend fun refresh() = when (state) {
        State.Opening -> Unit
        State.Open -> update()
        State.Unreachable, State.Unanswered, State.NeedsWebView -> open()
    }

    /** Ends the page and whatever it still waits for. */
    fun close() {
        forgetRequests()
        drawing?.cancel()
        // The next page may have opened already.
        if (inbox.onChange === onShared) inbox.onChange = {}
        loads.end()
        view?.destroy()
        view = null
    }

    private suspend fun update() {
        if (isUpdating) return
        isUpdating = true
        try {
            // The relay carries only so many messages a second, and the page needs its own files first.
            while (isLoading) delay(100.milliseconds)
            saved.update()
        } catch (_: LinkException) {
            // Without the machine, the copy does until the next time.
        } finally {
            isUpdating = false
        }
    }

    private fun load(path: String) {
        val view = view ?: newView().also { view = it }
        isLoading = true
        view.loadUrl("https://$host$path")
    }

    private fun forgetRequests() {
        for (id in requests.values) phone.cancel(id)
        requests.clear()
        errands.coroutineContext.cancelChildren()
    }

    // The page is a program, and has passed the checks in SavedUI. `open` has looked for the feature.
    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    private fun newView(): WebView {
        val isDebuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        WebView.setWebContentsDebuggingEnabled(isDebuggable)
        CookieManager.getInstance().setAcceptCookie(false)
        // Their requests don't come through `Client`, and the network has no business with this address.
        ServiceWorkerController.getInstance().serviceWorkerWebSettings.blockNetworkLoads = true
        return WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setGeolocationEnabled(false)
            // Neither Google nor whoever fills in forms has any business with a made-up address.
            settings.safeBrowsingEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            setBackgroundColor(Color.TRANSPARENT)
            webViewClient = Client()
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(this, SAY_WHEN_DRAWN, setOf("https://$host"))
            }
            WebViewCompat.addWebMessageListener(this, BRIDGE, setOf("https://$host")) {
                    _, message, origin, isMainFrame, reply ->
                // A frame can post messages too, and may be a page that an agent wrote.
                if (isMainFrame && origin == "https://$host".toUri()) message.data?.let { receive(it, reply::postMessage) }
            }
        }
    }

    // The bridge

    private fun receive(text: String, reply: (String) -> Unit) {
        tell = reply
        when (val message = PageMessage.parse(text)) {
            is PageMessage.Request -> {
                if (message.id in requests) return
                requests[message.id] = phone.ask(message.request, machine) { answer ->
                    if (answer == Answer.Ended || answer == Answer.Lost) requests -= message.id
                    reply(answer.toPage(message.id))
                }
            }
            is PageMessage.Refused -> reply(message.toPage())
            is PageMessage.Cancel -> requests.remove(message.id)?.let(phone::cancel)
            PageMessage.Machines -> onMachines()
            PageMessage.Drawn -> {
                drawing?.cancel()
                hasDrawn = true
            }
            is PageMessage.Notifications -> scope.launch { answer(message, reply) }
            is PageMessage.Pick ->
                scope.launch { reply(files.pick(message.from, message.original).toPage(message)) }
            is PageMessage.Shared -> reply(files.shared().toPage(message))
            is PageMessage.Taken -> files.drop(message.shares)
            is PageMessage.File ->
                errands.launch { reply(files.hand(message.path, message.name, message.ask).toPage(message)) }
            null -> Unit
        }
    }

    private suspend fun answer(asked: PageMessage.Notifications, reply: (String) -> Unit) {
        if (asked.ask == PageMessage.AboutNotifications.Settings) notices.openSettings()
        val permission =
            if (asked.ask == PageMessage.AboutNotifications.Request) notices.request() else notices.permission
        reply(permission.toPage(asked))
    }

    // Loading by address

    private fun isPage(url: Uri) = url.scheme == "https" && url.encodedAuthority == host

    /** Whether it is a made-up address, of this machine or another. The network must never hear of one. */
    private fun isMadeUp(url: Uri) =
        url.host.orEmpty().trimEnd('.').endsWith(WebStorage.DOMAIN, ignoreCase = true)

    private inner class Client : WebViewClient() {
        /** Runs on the web view's own threads. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url
            val isFromMachine = url.encodedPath.orEmpty().startsWith("/v1/")
            if (request.isForMainFrame) {
                // Leaves the page where it is. Posting a form gets here without `shouldOverrideUrlLoading`.
                if (!isPage(url) || isFromMachine || request.method != "GET") return PageLoads.nothing(204)
                // Before the new page can ask for anything.
                scope.launch { forgetRequests() }
            }
            return when {
                !isPage(url) -> {
                    val isWebsite = request.isForDocument && url.scheme !in FRAME_SCHEMES
                    if (isWebsite || isMadeUp(url)) PageLoads.nothing(404) else null
                }
                request.method != "GET" -> PageLoads.nothing(404)
                isFromMachine -> loads.fromMachine(request)
                url.encodedPath.orEmpty().startsWith(PickedFiles.PATH) ->
                    loads.picked(url.encodedPath.orEmpty()) ?: PageLoads.nothing(404)
                else -> loads.file(url.path.orEmpty()) {
                    // Nothing in the app leads away from a page that is empty, or that lacks a part.
                    if (request.isForMainFrame || isLoading) state = State.Unreachable
                } ?: PageLoads.nothing(if (request.isForMainFrame) 204 else 404)
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url
            // Android asks about a frame only if its address isn't a website.
            if (!request.isForMainFrame) return url.scheme !in FRAME_SCHEMES
            // If it isn't one of the page's own screens, `shouldInterceptRequest` stops it.
            if (isPage(url)) return false
            // Only a tap may leave the app, not a script.
            if (request.hasGesture()) openOutside(url)
            return true
        }

        override fun onPageFinished(view: WebView, url: String) {
            isLoading = false
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            canGoBack = view.canGoBack()
            val path = url.toUri().pathSegments
            onChat(if (path.size == 2 && path[0] == "chat") path[1] else null)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            // The view can't be used again. Returning false would end the app.
            forgetRequests()
            view.destroy()
            this@MachinePage.view = null
            // Off screen it couldn't fetch what it lacks. `refresh` opens it later.
            if (phone.isOnScreen) load("/") else state = State.Unreachable
            return true
        }
    }

    private fun openOutside(url: Uri) {
        if (url.scheme !in setOf("https", "http", "mailto") || isMadeUp(url)) return
        val intent = Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE)
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            // Nothing on this phone opens it, so there is nowhere to go.
        }
    }

    companion object {
        private const val BRIDGE = "tippiPhone"

        /** The same as on the iPhone. */
        private const val SAY_WHEN_DRAWN = """
            if (window === top) new PerformanceObserver((list, observer) => {
              if (!list.getEntriesByName('first-contentful-paint').length) return;
              observer.disconnect();
              window.$BRIDGE.postMessage('{"type":"drawn"}');
            }).observe({ type: 'paint', buffered: true });
        """

        /** Says that there is something to ask for. */
        private const val SHARED = """{"type":"shared"}"""
        private const val FIRST_WITH_EDGES = 144

        /** What tippi's web UI needs. Google Play keeps it newer than this on every phone that has it. */
        const val OLDEST_WEB_VIEW = 111

        /** Frames show previews, and never a website. */
        private val FRAME_SCHEMES = setOf("about", "blob", "data")

        /** Only what loads as a page of its own asks for HTML first, in the main frame or another. */
        private val WebResourceRequest.isForDocument
            get() = requestHeaders.entries
                .any { it.key.equals("accept", ignoreCase = true) && it.value.startsWith("text/html") }
    }
}

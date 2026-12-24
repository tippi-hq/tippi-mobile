package dev.tippi.mobile.web

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebStorage as WebsiteData
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.edit
import dev.tippi.mobile.link.DeviceID
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Where the web UIs of the paired machines are kept, each apart from the others. */
class WebStorage(private val root: File, private val context: Context) {
    private val hosts = context.getSharedPreferences("hosts", Context.MODE_PRIVATE)

    fun folder(machine: DeviceID): File = root.resolve(key(machine))

    /**
     * The host of a machine's page, so that the web view keeps what each of them stores apart. It is made up at
     * random. The network can get to hear of it, and must not learn the machine's ID.
     */
    fun host(machine: DeviceID): String = hosts.getString(key(machine), null)
        ?: (UUID.randomUUID().toString() + DOMAIN).also { hosts.edit { putString(key(machine), it) } }

    private fun key(machine: DeviceID) = machine.bytes.toHexString()

    /** Deletes what is left of machines that aren't paired any more. No page of theirs may be open. */
    suspend fun deleteAll(besides: List<DeviceID>) {
        val kept = besides.map(::key).toSet()
        val folders = withContext(Dispatchers.IO) { root.list().orEmpty() }
        for (key in hosts.all.keys + folders - kept) {
            // The name goes last. While it is there, the next start tries again.
            val host = hosts.getString(key, null)
            if (host != null && !deleteWebsiteData(host)) continue
            withContext(Dispatchers.IO) { root.resolve(key).deleteRecursively() }
            hosts.edit { remove(key) }
        }
    }

    /** Returns whether it worked. */
    private suspend fun deleteWebsiteData(host: String): Boolean = withContext(Dispatchers.Main) {
        if (WebView.getCurrentWebViewPackage() == null) return@withContext true
        WebsiteData.getInstance().deleteOrigin("https://$host")
        val done = CompletableDeferred<Boolean>()
        val view = eraser(done)
        try {
            view.loadDataWithBaseURL("https://$host/", ERASER, "text/html", null, null)
            withTimeoutOrNull(10.seconds) { done.await() } ?: false
        } finally {
            view.destroy()
        }
    }

    // It runs nothing but the script below.
    @SuppressLint("SetJavaScriptEnabled")
    private fun eraser(done: CompletableDeferred<Boolean>) = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.blockNetworkLoads = true
        webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String) {
                if (title == DONE) done.complete(true)
            }
        }
        webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                done.complete(false)
                // Returning false would end the app.
                return true
            }
        }
    }

    companion object {
        /** The machines' addresses end in this. No real one ever does. */
        const val DOMAIN = ".tippi.invalid"

        private const val DONE = "done"

        /** `deleteOrigin` leaves these behind, and only a page of the same origin can reach them. */
        private const val ERASER = """<script>(async () => {
            localStorage.clear();
            for (const name of await caches.keys()) await caches.delete(name);
            document.title = '$DONE';
        })()</script>"""
    }
}

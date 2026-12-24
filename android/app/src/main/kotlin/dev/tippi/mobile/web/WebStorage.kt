package dev.tippi.mobile.web

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebStorage as WebsiteData
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.tippi.mobile.link.DeviceID
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Where the web UIs of the paired machines are kept, each apart from the others. */
class WebStorage(private val root: File, private val context: Context) {
    fun folder(machine: DeviceID): File = root.resolve(name(machine))

    /** Deletes what is left of machines that aren't paired any more. No page of theirs may be open. */
    suspend fun deleteAll(besides: List<DeviceID>) {
        val kept = besides.map(::name)
        val left = withContext(Dispatchers.IO) { root.list().orEmpty() }.filter { it !in kept }
        for (name in left) {
            // The folder goes last. While it is there, the next start tries again.
            if (deleteWebsiteData(name)) withContext(Dispatchers.IO) { root.resolve(name).deleteRecursively() }
        }
    }

    /** Returns whether it worked. */
    private suspend fun deleteWebsiteData(name: String): Boolean = withContext(Dispatchers.Main) {
        if (WebView.getCurrentWebViewPackage() == null) return@withContext true
        WebsiteData.getInstance().deleteOrigin("https://$name")
        val done = CompletableDeferred<Boolean>()
        val view = eraser(done)
        try {
            view.loadDataWithBaseURL("https://$name/", ERASER, "text/html", null, null)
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
        /** A host for each machine, so that the web view keeps what their pages store apart. */
        fun name(machine: DeviceID) = machine.bytes.toHexString().chunked(LABEL_LENGTH).joinToString(".") + DOMAIN

        /** The machines' addresses end in this. No real one ever does. */
        const val DOMAIN = ".tippi.invalid"

        /** An ID is one character too long for a single DNS label. */
        private const val LABEL_LENGTH = 32
        private const val DONE = "done"

        /** `deleteOrigin` leaves these behind, and only a page of the same origin can reach them. */
        private const val ERASER = """<script>(async () => {
            localStorage.clear();
            for (const name of await caches.keys()) await caches.delete(name);
            document.title = '$DONE';
        })()</script>"""
    }
}

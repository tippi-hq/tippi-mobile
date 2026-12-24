package dev.tippi.mobile.push

import android.content.Intent
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.tippi.mobile.TippiApp
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Woken by a push. Google calls this on a thread of its own, one push after the other. */
class PushService : FirebaseMessagingService() {
    override fun handleIntent(intent: Intent) = super.handleIntent(withoutText(intent))

    override fun onMessageReceived(message: RemoteMessage) = withNotices { it.showNews() }

    /** Firebase's ID for this copy of the app is what it wakes the phone by. */
    override fun onRegistered(installationId: String) = withNotices { it.use(token = installationId) }

    /** Not used when registering by ID. Should Firebase ever change the token all the same, it registers anew. */
    @Deprecated("Firebase calls onRegistered instead.")
    override fun onNewToken(token: String) = withNotices { it.arrange() }

    /** Waits for the work, because Android may stop the app as soon as this returns. */
    private fun withNotices(work: suspend (Notices) -> Unit) = runBlocking<Unit> {
        withTimeoutOrNull(PATIENCE) {
            withContext(Dispatchers.Main) {
                val app = application as? TippiApp
                app?.openPhone()
                app?.notices?.let { work(it) }
            }
        }
    }

    private companion object {
        /** Android allows 20. */
        val PATIENCE = 19.seconds

        /** Google would show a push with text by itself, whatever it says. Ours say nothing. */
        fun withoutText(push: Intent): Intent = push.apply {
            removeExtra("gcm.n.e")
            removeExtra("gcm.notification.e")
        }
    }
}

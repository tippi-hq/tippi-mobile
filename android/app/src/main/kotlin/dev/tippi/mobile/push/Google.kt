package dev.tippi.mobile.push

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityTokenRequest
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.base64URL
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * What only Google can give: a token to wake this phone by, and the proof that this is the real app. A copy
 * built by others gets neither, because it lacks the values of tippi's Firebase project.
 */
class Google(private val context: Context) {
    private val project get() = FirebaseApp.getApps(context).firstOrNull()

    /** Asks for the token. [PushService] is given it, each time and whenever it changes. */
    fun register() {
        if (project == null) return
        FirebaseMessaging.getInstance().register().addOnFailureListener {
            // It is asked again the next time the app is opened. Only its kind, because the rest is Google's.
            Log.w("tippi", "Google gave this phone no push token: ${it.javaClass.simpleName}")
        }
    }

    suspend fun prove(hash: ByteArray): String {
        val number = project?.options?.gcmSenderId?.toLongOrNull()
        val request = IntegrityTokenRequest.builder().setNonce(hash.base64URL)
            .apply { number?.let(::setCloudProjectNumber) }.build()
        return IntegrityManagerFactory.create(context).requestIntegrityToken(request).result()?.token()
            ?: throw LinkException(LinkError.Refused)
    }

    /** Null if it failed. Google's reasons make no difference: it is tried again the next time. */
    private suspend fun <T : Any> Task<T>.result(): T? = suspendCancellableCoroutine { waiting ->
        addOnCompleteListener { waiting.resume(if (it.isSuccessful) it.result else null) }
    }
}

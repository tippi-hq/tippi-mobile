package dev.tippi.mobile.push

import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.Primitives
import dev.tippi.mobile.link.base64URL
import java.io.IOException
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/**
 * tippi's own relay, as far as waking phones goes. Only it can, whichever relay the phone is paired through.
 * tippi cloud's docs/protocol.md describes it. [prove] has Google vouch for this app, and for the hash it is
 * given. [post] returns the status of the answer.
 */
class PushRelay(
    private val prove: suspend (hash: ByteArray) -> String,
    private val post: suspend (url: String, json: String) -> Int = ::send,
) {
    /** Lets whoever has this key wake this phone, through Google. */
    suspend fun register(key: ByteArray, token: String) {
        val covered = "tippi wake v1\u0000$HOST\u0000".encodeToByteArray() + key + token.encodeToByteArray()
        val proof = prove(Primitives.sha256(covered))
        tell(
            "register",
            JSONObject().put("platform", "android").put("key", key.base64URL).put("token", token)
                .put("proof", proof))
    }

    suspend fun forget(key: ByteArray) = tell("forget", JSONObject().put("key", key.base64URL))

    private suspend fun tell(what: String, content: JSONObject) {
        val status = post("https://$HOST/v1/push/$what", content.toString())
        if (status != 204) throw LinkException(LinkError.Refused)
    }

    private companion object {
        const val HOST = "relay.tippi.dev"

        /** It follows no redirects, because the key and the token are for this relay only. */
        val client = OkHttpClient.Builder().followRedirects(false).build()

        suspend fun send(url: String, json: String): Int {
            val body = json.toRequestBody("application/json".toMediaType())
            val call = client.newCall(Request.Builder().url(url).post(body).build())
            val status = suspendCancellableCoroutine { waiting ->
                waiting.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onResponse(call: Call, response: Response) {
                        response.close()
                        waiting.resume(response.code)
                    }

                    override fun onFailure(call: Call, e: IOException) = waiting.resume(null)
                })
            }
            return status ?: throw LinkException(LinkError.Closed)
        }
    }
}

package dev.tippi.mobile.link

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject

/** Reads the test vectors that tippi cloud publishes. Both apps have to match them. */
fun vectors(name: String) = JSONObject(
    InstrumentationRegistry.getInstrumentation().context.assets.open("$name.json")
        .bufferedReader().use { it.readText() })

fun JSONObject.raw(name: String): ByteArray = requireNotNull(getString(name).fromBase64URL())

fun JSONObject.envelope(name: String = "envelope"): Envelope = requireNotNull(Envelope.parse(raw(name)))

fun JSONObject.list(name: String): List<JSONObject> = getJSONArray(name).map { getJSONObject(it) }

fun JSONObject.texts(name: String): List<String> = getJSONArray(name).map { getString(it) }

private fun <T> JSONArray.map(read: JSONArray.(Int) -> T): List<T> = (0 until length()).map { read(it) }

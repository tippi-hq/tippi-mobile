package dev.tippi.mobile.link

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.StringReader

/**
 * Reads the texts and numbers of a JSON object, all as text, and skips the rest. Returns null if it
 * isn't exactly one object. `JSONObject` won't do for what a stranger wrote: enough nested brackets
 * overflow its stack.
 */
fun readJson(text: String): Map<String, String>? = try {
    JsonReader(StringReader(text)).use { reader ->
        val values = mutableMapOf<String, String>()
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            when (reader.peek()) {
                JsonToken.STRING, JsonToken.NUMBER -> values[name] = reader.nextString()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        values.takeIf { reader.peek() == JsonToken.END_DOCUMENT }
    }
} catch (_: IOException) {
    null
} catch (_: RuntimeException) {
    // JsonReader throws several kinds for bad input, more than it says.
    null
}

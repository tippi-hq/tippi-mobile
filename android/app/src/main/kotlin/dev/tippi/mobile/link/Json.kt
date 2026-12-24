package dev.tippi.mobile.link

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.StringReader

/**
 * Reads what must be exactly one JSON value. Returns null if it isn't, or if [read] throws because of what
 * it finds. `JSONObject` won't do for what a stranger wrote: enough nested brackets overflow its stack.
 */
fun <T> readJson(text: String, read: JsonReader.() -> T): T? = try {
    JsonReader(StringReader(text)).use { reader ->
        val value = reader.read()
        value.takeIf { reader.peek() == JsonToken.END_DOCUMENT }
    }
} catch (_: IOException) {
    null
} catch (_: RuntimeException) {
    // JsonReader throws several kinds for bad input, more than it says.
    null
}

/** Reads the texts and numbers of a JSON object, all as text, and skips the rest. */
fun readJson(text: String): Map<String, String>? = readJson(text) {
    val values = mutableMapOf<String, String>()
    fields { name ->
        when (peek()) {
            JsonToken.STRING, JsonToken.NUMBER -> values[name] = nextString()
            else -> skipValue()
        }
    }
    values
}

/** Goes through an object. [read] has to take or skip each value. Null counts as left out. */
fun JsonReader.fields(read: (name: String) -> Unit) {
    beginObject()
    while (hasNext()) {
        val name = nextName()
        if (peek() == JsonToken.NULL) skipValue() else read(name)
    }
    endObject()
}

/** Unlike `nextString`, it doesn't take a number for a text. */
fun JsonReader.text(): String {
    check(peek() == JsonToken.STRING)
    return nextString()
}

/** Unlike `nextInt`, it doesn't take a text for a number. */
fun JsonReader.number(): Int {
    check(peek() == JsonToken.NUMBER)
    return nextInt()
}

/** An object whose values are all texts. */
fun JsonReader.texts(): Map<String, String> = buildMap { fields { put(it, text()) } }

/** A list whose values are all of one kind. */
fun <T> JsonReader.list(read: JsonReader.() -> T): List<T> = buildList {
    beginArray()
    while (peek() != JsonToken.END_ARRAY) add(read())
    endArray()
}

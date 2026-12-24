package dev.tippi.mobile.web

import android.util.JsonReader
import dev.tippi.mobile.link.fields
import dev.tippi.mobile.link.number
import dev.tippi.mobile.link.readJson
import dev.tippi.mobile.link.text
import org.json.JSONArray
import org.json.JSONObject

/** The files of a machine's web UI, as the machine lists them, and the policy that its pages run under. */
data class WebUI(val policy: String, val files: List<File>) {
    data class File(val path: String, val type: String, val size: Int, val sha256: String)

    /** Whether this app can keep it. A machine may have been broken into, so its word isn't enough. */
    val isAcceptable
        get() = files.size <= MOST_FILES &&
            files.all { it.size in 0..LARGEST_FILE && it.path.startsWith("/") && HASH.matches(it.sha256) } &&
            files.sumOf { it.size.toLong() } <= LARGEST_TOTAL && files.any { it.path == PAGE }

    /** The page shows its own screens for paths that aren't files. */
    fun file(path: String): File? {
        files.find { it.path == path }?.let { return it }
        return if ('.' in path.trimEnd('/').substringAfterLast('/')) null else files.find { it.path == PAGE }
    }

    fun encoded(): ByteArray {
        val all = files.map {
            JSONObject().put("path", it.path).put("type", it.type).put("size", it.size).put("sha256", it.sha256)
        }
        return JSONObject().put("policy", policy).put("files", JSONArray(all)).toString().encodeToByteArray()
    }

    companion object {
        private const val PAGE = "/index.html"
        private const val LARGEST_FILE = 10 * 1024 * 1024
        private const val LARGEST_TOTAL = 100 * 1024 * 1024
        private const val MOST_FILES = 5000
        private val HASH = Regex("[0-9a-f]{64}")

        /** Returns null unless it has everything that a list needs. */
        fun parse(json: ByteArray): WebUI? = readJson(json.decodeToString()) {
            var policy: String? = null
            var files: List<File>? = null
            fields { name ->
                when (name) {
                    "policy" -> policy = text()
                    "files" -> files = buildList {
                        beginArray()
                        while (hasNext()) add(file())
                        endArray()
                    }
                    else -> skipValue()
                }
            }
            WebUI(checkNotNull(policy), checkNotNull(files))
        }

        private fun JsonReader.file(): File {
            var path: String? = null
            var type: String? = null
            var size: Int? = null
            var sha256: String? = null
            fields { name ->
                when (name) {
                    "path" -> path = text()
                    "type" -> type = text()
                    "size" -> size = number()
                    "sha256" -> sha256 = text()
                    else -> skipValue()
                }
            }
            return File(checkNotNull(path), checkNotNull(type), checkNotNull(size), checkNotNull(sha256))
        }
    }
}

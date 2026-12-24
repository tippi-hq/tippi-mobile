package dev.tippi.mobile.files

import dev.tippi.mobile.web.PageMessage
import java.io.File
import kotlinx.coroutines.CompletableDeferred

/** A user who picks these, and looks at what is opened. */
class FakeScreen : FileScreen {
    var picks = listOf<Pair<String, ByteArray>>()
    var unreadable = listOf<String>()
    var saves = true
    var hasApp = true

    /** Until then the user is still choosing a place. */
    var chooses = CompletableDeferred(Unit)

    /** What was opened or saved, and its content by name. */
    val seen = mutableMapOf<String, ByteArray>()
    var last: LocalFile? = null
        private set
    val said = mutableListOf<String>()

    override suspend fun pick(source: PageMessage.Source, folder: File) = Picked(
        picks.map { (name, content) ->
            LocalFile(LocalFile.place(name, folder).apply { writeBytes(content) }, name, LocalFile.typeOf(name))
        },
        unreadable)

    override fun open(file: LocalFile): Boolean {
        see(file)
        return hasApp
    }

    override suspend fun save(file: LocalFile): Boolean {
        see(file)
        chooses.await()
        return saves
    }

    override fun sayUnreadable(names: List<String>) {
        said += names
    }

    private fun see(file: LocalFile) {
        last = file
        seen[file.name] = file.file.readBytes()
    }
}

package dev.tippi.mobile.web

import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.Primitives
import dev.tippi.mobile.link.assertFails
import dev.tippi.mobile.link.onMain
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedUITest {
    /** A machine's files, which a test can change. It answers on the main thread, as a real one does. */
    private class Server {
        val files = mutableMapOf("/index.html" to "page", "/a.js" to "code")
        var isReachable = true

        /** Files whose first answer is lost on the way. */
        val loses = mutableSetOf<String>()
        var busiest = 0
        private var busy = 0

        /** Changes the list after it is made. */
        var tamper: (List<WebUI.File>) -> List<WebUI.File> = { it }
        val fetched = mutableListOf<String>()

        suspend fun fetch(path: String) = withContext(Dispatchers.Main) {
            if (!isReachable) throw LinkException(LinkError.Closed)
            fetched += path
            busy += 1
            busiest = maxOf(busiest, busy)
            delay(5.milliseconds)
            busy -= 1
            if (loses.remove(path)) throw LinkException(LinkError.Closed)
            if (path == SavedUI.LIST_PATH) return@withContext list().encoded()
            files[path]?.encodeToByteArray() ?: throw LinkException(LinkError.Refused)
        }

        private fun list() = WebUI(
            "default-src 'self'",
            tamper(files.map { (path, text) ->
                val content = text.encodeToByteArray()
                WebUI.File(path, "text/plain", content.size, Primitives.sha256(content).toHexString())
            }))
    }

    private val folder =
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.resolve("test web ui")
    private val files = folder.resolve("files")
    private val server = Server()

    private fun saved() = SavedUI(folder, server::fetch)

    @After
    fun delete() {
        folder.deleteRecursively()
    }

    private suspend fun SavedUI.read(path: String, version: WebUI) =
        content(requireNotNull(version.file(path))).decodeToString()

    private fun spoil() = files.listFiles().orEmpty().forEach { it.writeText("evil") }

    @Test
    fun theCopyWorksWithoutTheMachine() = onMain {
        val first = saved()
        assertEquals("page", first.read("/", first.open()))
        first.update()
        server.isReachable = false
        val second = saved()
        assertEquals("code", second.read("/a.js", second.open()))
    }

    /** The machine refuses more than 32 requests at once, and the page would then not open. */
    @Test
    fun aPageThatNeedsManyFilesGetsThemInTurn() = onMain {
        for (number in 1..60) server.files["/$number.js"] = "code $number"
        server.loses += "/7.js"
        val saved = saved()
        val version = saved.open()
        coroutineScope {
            // The page and an update want the same ones.
            launch { saved.update() }
            for (file in version.files) launch { saved.content(file) }
        }
        assertTrue(server.busiest <= 9)
        val fetched = server.fetched.filter { it != SavedUI.LIST_PATH }
        assertEquals(63, fetched.size)
        assertEquals(62, fetched.toSet().size)
    }

    @Test
    fun anUpdateLeavesTurnsForThePage() = onMain {
        for (number in 1..60) server.files["/$number.js"] = "code $number"
        saved().update()
        assertEquals(4, server.busiest)
    }

    @Test
    fun theFirstTimeNeedsTheMachine() = onMain {
        server.isReachable = false
        assertFails(LinkError.Closed) { saved().open() }
    }

    @Test
    fun aNewVersionWaitsUntilThePageOpensAgain() = onMain {
        saved().update()
        val saved = saved()
        val old = saved.open()
        server.files["/index.html"] = "new page"
        server.files -= "/a.js"
        server.files["/b.js"] = "new code"
        saved.update()
        assertEquals("code", saved.read("/a.js", old))
        val new = saved.open()
        assertEquals("new page", saved.read("/", new))
        assertNull(new.file("/a.js"))
        // The old files are deleted once nothing uses them.
        assertEquals(4, files.list().orEmpty().size)
        server.files["/b.js"] = "newer code"
        saved.update()
        assertEquals(3, files.list().orEmpty().size)
    }

    @Test
    fun anUpdateThatStopsHalfwayChangesNothing() = onMain {
        saved().update()
        server.files["/index.html"] = "new page"
        server.tamper = { it + LOST }
        assertFails(LinkError.Refused) { saved().update() }
        val after = saved()
        server.isReachable = false
        val version = after.open()
        assertEquals("page" to "code", after.read("/", version) to after.read("/a.js", version))
    }

    @Test
    fun updatesThatNeverFinishDoNotFillThePhone() = onMain {
        saved().update()
        server.tamper = { it + LOST }
        for (number in 1..5) {
            server.files["/a.js"] = "code $number"
            assertFails(LinkError.Refused) { saved().update() }
        }
        // The saved version, and what is new in the last one.
        assertTrue(files.list().orEmpty().size <= 3)
    }

    @Test
    fun aFileThatIsNotWhatTheListSaysIsRefused() = onMain {
        val saved = saved()
        val version = saved.open()
        server.files["/a.js"] = "evil"
        assertFails(LinkError.Refused) { saved.read("/a.js", version) }
        assertEquals(0, files.list().orEmpty().size)
    }

    @Test
    fun aFileOfAnotherSizeThanTheListSaysIsRefused() = onMain {
        server.tamper = { files -> files.map { it.copy(size = it.size - 1) } }
        val saved = saved()
        val version = saved.open()
        assertFails(LinkError.Refused) { saved.read("/a.js", version) }
    }

    @Test
    fun aChangedCopyIsNotUsed() = onMain {
        val saved = saved()
        saved.update()
        spoil()
        assertEquals("code", saved.read("/a.js", saved.open()))
        server.isReachable = false
        spoil()
        for (file in saved.open().files) assertFails(LinkError.Closed) { saved.content(file) }
    }

    @Test
    fun aChangedListIsNotUsed() = onMain {
        saved().update()
        server.isReachable = false
        val list = folder.resolve("list.json")
        for (wrong in listOf("", "{}", """{"policy":"","files":[]}""")) {
            list.writeText(wrong)
            assertFails(LinkError.Closed) { saved().open() }
        }
    }

    @Test
    fun aListThatCannotBeRightIsRefused() = onMain {
        val file = PAGE.copy(path = "/a")
        val wrongLists = listOf(
            emptyList(), listOf(PAGE, file.copy(path = "a")), listOf(PAGE, file.copy(size = -1)),
            listOf(PAGE, file.copy(size = 11 * 1024 * 1024)),
            // The hash names the file on disk.
            listOf(PAGE, file.copy(sha256 = "../../" + "a".repeat(58))), listOf(PAGE, file.copy(sha256 = "a")),
            List(5001) { PAGE }, listOf(PAGE) + List(11) { file.copy(size = 10 * 1024 * 1024) })
        for (files in wrongLists) {
            server.tamper = { files }
            assertFails(LinkError.Refused) { saved().open() }
        }
    }

    @Test
    fun onlyThePagesOwnPathsShowThePage() {
        val version = WebUI("", listOf(PAGE, PAGE.copy(path = "/a.js")))
        assertTrue(version.isAcceptable)
        assertEquals(PAGE, version.file("/chat/1"))
        assertEquals("/a.js", version.file("/a.js")?.path)
        assertNull(version.file("/b.js"))
        assertFalse(WebUI("", listOf(PAGE.copy(path = "/a.js"))).isAcceptable)
    }

    private companion object {
        val PAGE = WebUI.File("/index.html", "", 1, "a".repeat(64))
        val LOST = WebUI.File("/lost.js", "", 1, "0".repeat(64))
    }
}

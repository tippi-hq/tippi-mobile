package dev.tippi.mobile.files

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.until
import dev.tippi.mobile.machines.Message
import dev.tippi.mobile.machines.PhoneBench
import dev.tippi.mobile.web.PageMessage.AboutFile
import dev.tippi.mobile.web.PageMessage.Source
import java.io.ByteArrayOutputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Files between the page and the rest of the phone. */
class PageFilesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = context.cacheDir.resolve("test files")
    private val picked = PickedFiles(folder)
    private val screen = FakeScreen()
    private val mac = FakeMachine()

    /** What the machine has, and how it answers. */
    private var content = ByteArray(0)
    private var losses = 0
    private var isSilent = false
    private var knowsRanges = true
    private var claimedRange: String? = null
    private var onAsk = {}

    private class Paired(val bench: PhoneBench, val files: PageFiles)

    @After
    fun delete() {
        folder.deleteRecursively()
    }

    private fun test(work: suspend Paired.() -> Unit) = PhoneBench.test { bench ->
        bench.serve(mac)
        mac.reply = { if (it is Message.Request) answer(it) else emptyList() }
        bench.phone.isOnScreen = true
        bench.pair(mac.code())
        val inbox = SharedInbox(context, bench.scope, picked)
        Paired(bench, PageFiles(context, mac.id, bench.phone, screen, picked, inbox)).work()
    }

    private fun answer(request: Message.Request): List<Message> {
        onAsk()
        if (isSilent) return emptyList()
        if (losses > 0) {
            losses -= 1
            return listOf(Message.Cancel(request.id))
        }
        val range = Regex("bytes=(\\d+)-(\\d+)").matchEntire(request.headers["range"].orEmpty())?.groupValues
        val start = range?.get(1)?.toInt() ?: 0
        val isPart = knowsRanges && range != null && start < content.size
        val end = if (isPart) minOf(range[2].toInt(), content.size - 1) else content.size - 1
        val headers =
            if (isPart) mapOf("content-range" to (claimedRange ?: "bytes $start-$end/${content.size}")) else emptyMap()
        // As the engine does: no message of the link may be larger.
        val pieces = content.copyOfRange(start, end + 1).asList().chunked(40_000) { it.toByteArray() }
            .ifEmpty { listOf(ByteArray(0)) }
        return pieces.mapIndexed { number, piece ->
            val part = Message.Part(piece, more = number < pieces.size - 1)
            if (number == 0) Message.Response(request.id, if (isPart) 206 else 200, headers, part)
            else Message.Next(request.id, number, part)
        }
    }

    private val left get() = folder.list().orEmpty().size
    private val asked get() = mac.received.count { it is Message.Request }

    @Test
    fun aFileIsOpenedOrSaved() = test {
        content = "answer".encodeToByteArray()
        assertEquals(PageFiles.Status.Done, files.hand("$PATH/content?path=a.txt", "a.txt", AboutFile.Open))
        assertArrayEquals(content, screen.seen["a.txt"])
        assertEquals("text/plain", screen.last?.type)
        // The other app may still be reading it.
        assertEquals(1, left)
        assertEquals(PageFiles.Status.Done, files.hand(PATH, "b.txt", AboutFile.Save))
        screen.saves = false
        assertEquals(PageFiles.Status.Cancelled, files.hand(PATH, "b.txt", AboutFile.Save))
        screen.hasApp = false
        assertEquals(PageFiles.Status.Failed, files.hand(PATH, "b.xyz", AboutFile.Open))
        assertEquals(1, left)
    }

    @Test
    fun aFileComesInPieces() = test {
        for ((size, pieces) in listOf(0 to 1, 1 to 1, PIECE to 1, PIECE + 1 to 2)) {
            content = ByteArray(size) { (it / 1000).toByte() }
            val before = asked
            assertEquals(PageFiles.Status.Done, files.hand(PATH, "a", AboutFile.Save))
            assertArrayEquals(content, screen.seen["a"])
            assertEquals(pieces, asked - before)
        }
    }

    @Test
    fun anEngineThatKnowsNoPartsSendsItAll() = test {
        content = ByteArray(PIECE + 1)
        knowsRanges = false
        assertEquals(PageFiles.Status.Done, files.hand(PATH, "a", AboutFile.Save))
        assertEquals(1, asked)
    }

    @Test
    fun aLostPieceIsAskedForAgain() = test {
        content = "answer".encodeToByteArray()
        losses = 2
        val place = LocalFile.place("a", folder)
        bench.phone.downloadFile(PATH, mac.id, place, pause = Duration.ZERO)
        assertArrayEquals(content, place.readBytes())
        losses = 3
        val failure = try {
            bench.phone.downloadFile(PATH, mac.id, place, pause = Duration.ZERO)
            null
        } catch (failure: LinkException) {
            failure.error
        }
        assertEquals(LinkError.Closed, failure)
    }

    @Test
    fun aFileThatIsTooLargeOrChangesOnTheWayIsNotOpened() = test {
        content = ByteArray(6)
        claimedRange = "bytes 0-5/${PickedFiles.LARGEST + 1}"
        assertEquals(PageFiles.Status.TooLarge, files.hand(PATH, "a", AboutFile.Open))
        // Another part than was asked for, and more than there is.
        for (range in listOf("bytes 5-10/6", "bytes 0-5/1", "bytes 0-5/*", "all")) {
            claimedRange = range
            assertEquals(PageFiles.Status.Failed, files.hand(PATH, "a", AboutFile.Open))
        }
        claimedRange = null
        content = ByteArray(PIECE + 1)
        onAsk = { content += 0 }
        assertEquals(PageFiles.Status.Failed, files.hand(PATH, "a", AboutFile.Open))
        assertTrue(screen.seen.isEmpty())
        assertEquals(0, left)
    }

    @Test
    fun aFileThatNobodyWantsAnyMoreIsDeletedButASavedOneIsFinished() = test {
        isSilent = true
        val fetching = bench.scope.launch { files.hand(PATH, "a", AboutFile.Open) }
        until { left == 1 && asked == 1 }
        fetching.cancelAndJoin()
        assertEquals(0, left)
        isSilent = false
        content = "answer".encodeToByteArray()
        screen.chooses = CompletableDeferred()
        val saving = bench.scope.launch { files.hand(PATH, "b", AboutFile.Save) }
        until { screen.seen.isNotEmpty() }
        saving.cancel()
        delay(50.milliseconds)
        assertEquals(1, left)
        screen.chooses.complete(Unit)
        until { left == 0 }
        assertTrue(screen.seen.keys == setOf("b"))
    }

    @Test
    fun onlyOneFileIsOnItsWayAtATime() = test {
        isSilent = true
        val all = List(5) { bench.scope.launch { files.hand(PATH, "a", AboutFile.Open) } }
        until { asked == 1 }
        delay(50.milliseconds)
        assertEquals(1 to 1, asked to left)
        for (each in all) each.cancelAndJoin()
    }

    @Test
    fun onlyAProjectsFilesAreFetched() = test {
        val paths = listOf(
            "/v1/sessions/x", "/index.html", "https://example.com/v1/projects/", "$PATH/../../sessions",
            "$PATH/%2e%2E/x", "$PATH/.%2e", "$PATH/./x", "$PATH\\..\\x", "$PATH/.\t./x", "$PATH/%zz", "$PATH/é",
            "$PATH/" + "a".repeat(8192))
        for (path in paths) {
            assertEquals(PageFiles.Status.Failed, files.hand(path, "a", AboutFile.Open))
        }
        assertEquals(0, asked)
    }

    @Test
    fun aNameNeverLeadsOutOfItsFolder() = test {
        val names = mapOf(
            "../../a.txt" to "_.._a.txt", "/etc/passwd" to "_etc_passwd", ".hidden" to "hidden", "" to "file",
            ".." to "file", "a\u202Etxt.exe" to "a_txt.exe", "a\u0000b" to "a_b",
            "é".repeat(300) + ".pdf" to "é".repeat(98) + ".pdf", "a".repeat(100) + "." + "b".repeat(199) to "b".repeat(199))
        for ((name, safe) in names) {
            assertEquals(PageFiles.Status.Done, files.hand(PATH, name, AboutFile.Save))
            assertEquals(safe, screen.last?.file?.name)
            assertEquals(folder, screen.last?.file?.parentFile?.parentFile)
        }
    }

    @Test
    fun whatCannotBeReadIsNamedAndTheRestIsSent() = test {
        val photo = ByteArrayOutputStream()
        createBitmap(300, 300).compress(Bitmap.CompressFormat.PNG, 100, photo)
        screen.picks = listOf(
            "broken.png" to photo.toByteArray().copyOf(photo.size() / 2), "a.txt" to "hi".encodeToByteArray())
        screen.unreadable = listOf("cloud.heic")
        val sent = files.pick(Source.Photos, original = false).single()
        assertEquals("a.txt", sent.name)
        assertEquals(listOf("cloud.heic", "broken.png"), screen.said)
        assertEquals("hi", picked.take(requireNotNull(sent.path))?.use { it.readBytes().decodeToString() })
        assertNull(picked.take(sent.path))
        assertEquals(0, left)
    }

    @Test
    fun aFileOrAnOriginalStaysAsItIs() = test {
        screen.picks = listOf("a.jpg" to "not a photo".encodeToByteArray())
        assertEquals("a.jpg", files.pick(Source.Files, original = false).single().name)
        assertEquals("a.jpg", files.pick(Source.Photos, original = true).single().name)
        assertTrue(screen.said.isEmpty())
    }

    @Test
    fun whatIsTooLargeToSendIsNamedWithoutAPath() {
        val file = LocalFile.place("a.zip", folder)
        file.outputStream().use { it.channel.truncate(0).position(PickedFiles.LARGEST).write(java.nio.ByteBuffer.allocate(1)) }
        assertEquals(
            PhoneFile("a.zip", "application/zip", PickedFiles.LARGEST + 1, null),
            picked.add(LocalFile(file, "a.zip", "application/zip")))
        assertEquals(0, left)
    }

    @Test
    fun whatAnEarlierRunLeftIsDeleted() {
        LocalFile.place("a", folder)
        assertEquals(1, left)
        PickedFiles(folder)
        assertFalse(folder.exists())
    }

    private companion object {
        const val PATH = "/v1/projects/x"
        const val PIECE = 5 * 1024 * 1024
    }
}

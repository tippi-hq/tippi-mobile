package dev.tippi.mobile.files

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.link.onMain
import dev.tippi.mobile.link.until
import kotlinx.coroutines.CoroutineScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** From another app's share sheet to the page. */
class SharingTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = context.cacheDir.resolve("test files")
    private val picked = PickedFiles(folder)

    /** Files that Android itself keeps, so they come from another app. */
    private val others = mutableListOf<Uri>()

    @After
    fun delete() {
        folder.deleteRecursively()
        for (uri in others) context.contentResolver.delete(uri, null, null)
    }

    private fun file(name: String, type: String, content: ByteArray): Uri {
        val about = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, type)
        }
        val uri = requireNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, about))
        others += uri
        context.contentResolver.openOutputStream(uri).use { requireNotNull(it).write(content) }
        return uri
    }

    private fun test(work: suspend (SharedInbox) -> Unit) = onMain { scope: CoroutineScope ->
        work(SharedInbox(context, scope, picked))
    }

    private suspend fun SharedInbox.share(intent: Intent): SharedInbox.Contents {
        receive(intent)
        until { !contents().isWaiting }
        return contents()
    }

    private fun read(file: PhoneFile) = picked.take(requireNotNull(file.path))?.use { it.readBytes().decodeToString() }

    private val left get() = folder.list().orEmpty().size

    /** What the user is told about, while the page asks at every change. */
    private suspend fun SharedInbox.unreadable(intent: Intent): List<String> {
        val said = mutableListOf<String>()
        onChange = { said += contents().unreadable }
        receive(intent)
        until { !contents().isWaiting }
        return said
    }

    private fun send(uri: Uri) = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uri)

    @Test
    fun filesAndTextStayUntilThePageHasPutThemInAChat() = test { inbox ->
        val files = arrayListOf(
            file("a.txt", "text/plain", "one".encodeToByteArray()),
            file("b.pdf", "application/pdf", "two".encodeToByteArray()))
        val shared = inbox.share(
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, files)
                .putExtra(Intent.EXTRA_TEXT, "Look at this"))
        assertEquals("Look at this", shared.text)
        assertEquals(listOf("a.txt" to "text/plain", "b.pdf" to "application/pdf"), shared.files.map { it.name to it.type })
        assertEquals(listOf("one", "two"), shared.files.map(::read))
        // The page was loaded again, or the user looks at another machine.
        val again = inbox.contents()
        assertEquals(shared.shares to listOf("one", "two"), again.shares to again.files.map(::read))
        inbox.drop(listOf("another"))
        assertEquals(2, left)
        inbox.drop(shared.shares)
        assertEquals(0, left)
        assertTrue(inbox.contents().shares.isEmpty())
    }

    @Test
    fun theUserMayShareMoreBeforeThePageAsks() = test { inbox ->
        for (text in listOf("one", "two")) {
            inbox.receive(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, text))
        }
        assertTrue(inbox.contents().isWaiting)
        until { !inbox.contents().isWaiting }
        val both = inbox.contents()
        assertEquals("one\n\ntwo", both.text)
        var news = 0
        inbox.onChange = { news += 1 }
        inbox.drop(both.shares.take(1))
        assertEquals("two" to 1, inbox.contents().text to news)
        inbox.drop(both.shares)
        assertEquals("" to 1, inbox.contents().text to news)
    }

    /** It could otherwise have tippi read its own keys, and send them to a machine. */
    @Test
    fun anAppCanNotShareWhatIsTippisOwn() = test { inbox ->
        val own = folder.resolve("own").apply { parentFile?.mkdirs() }
        own.writeText("secret")
        val opened = context.cacheDir.resolve("files/own/a.txt").apply { parentFile?.mkdirs() }
        opened.writeText("secret")
        val address = FileProvider.getUriForFile(context, "${context.packageName}.files", opened)
        val asAnotherUser = address.toString().replace("content://", "content://0@").toUri()
        for (uri in listOf(own.toUri(), address, asAnotherUser, "android.resource://${context.packageName}/raw/keep".toUri())) {
            val said = inbox.unreadable(send(uri))
            val shared = inbox.contents()
            assertTrue("$uri", shared.files.isEmpty())
            assertEquals("$uri", 1, said.size)
        }
        opened.parentFile?.deleteRecursively()
    }

    @Test
    fun whatCannotBeReadIsNamed() = test { inbox ->
        // Another app's, without its leave, and one that isn't there.
        for (uri in listOf("content://com.android.contacts/contacts/1/photo", "content://nobody/a/b.txt")) {
            assertEquals(listOf(uri.substringAfterLast('/')), inbox.unreadable(send(uri.toUri())))
            // Once is enough.
            assertTrue(inbox.contents().run { files.isEmpty() && unreadable.isEmpty() })
        }
        assertEquals(0, left)
    }

    @Test
    fun whatIsNoPhotoOrVideoAfterAllStaysAsItIs() = test { inbox ->
        for ((name, type) in listOf("a.jpg" to "image/jpeg", "a.ts" to "video/mp2ts", "a.xyz" to "application/x-xyz")) {
            val shared = inbox.share(send(file(name, type, "let a = 1".encodeToByteArray())))
            assertEquals("let a = 1", read(shared.files.single()))
            assertTrue(shared.unreadable.isEmpty())
            inbox.drop(shared.shares)
        }
    }

    @Test
    fun anythingElseIsIgnored() = test { inbox ->
        var news = 0
        inbox.onChange = { news += 1 }
        inbox.receive(Intent(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_TEXT, "a"))
        inbox.receive(Intent(Intent.ACTION_SEND))
        inbox.receive(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, "no address"))
        inbox.receive(Intent(Intent.ACTION_SEND_MULTIPLE).putExtra(Intent.EXTRA_STREAM, Bundle()))
        assertEquals(0, news)
        val shared = inbox.share(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "b".repeat(200_000)))
        assertEquals(100_000, shared.text.length)
    }
}

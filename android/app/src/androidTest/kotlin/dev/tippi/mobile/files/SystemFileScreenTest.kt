package dev.tippi.mobile.files

import android.app.Activity
import android.app.Instrumentation.ActivityResult
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.MainActivity
import dev.tippi.mobile.link.onMain
import dev.tippi.mobile.web.PageMessage.Source
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The system's own screens, with their answers made up. */
class SystemFileScreenTest {
    private val tests = InstrumentationRegistry.getInstrumentation()
    private val context = tests.targetContext
    private val folder = context.cacheDir.resolve("files/test")
    private val others = mutableListOf<Uri>()
    private val scenario = ActivityScenario.launch(MainActivity::class.java)

    @After
    fun end() {
        scenario.close()
        folder.deleteRecursively()
        for (uri in others) context.contentResolver.delete(uri, null, null)
    }

    private fun document(name: String): Uri {
        val about = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }
        return requireNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, about))
            .also { others += it }
    }

    private fun file(text: String): LocalFile {
        val place = LocalFile.place("a.txt", folder).apply { writeText(text) }
        return LocalFile(place, "a.txt", "text/plain")
    }

    /** [answer] is what the user does on the screen for [action]. */
    private fun test(action: String, answer: Intent?, work: suspend CoroutineScope.(SystemFileScreen) -> Unit) {
        val result = ActivityResult(if (answer == null) Activity.RESULT_CANCELED else Activity.RESULT_OK, answer)
        val filter = IntentFilter(action).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataType("*/*")
            addDataType("text/plain")
        }
        val monitor = tests.addMonitor(filter, result, true)
        lateinit var activity: ComponentActivity
        scenario.onActivity { activity = it }
        try {
            onMain { scope: CoroutineScope -> scope.work(SystemFileScreen(activity)) }
        } finally {
            tests.removeMonitor(monitor)
        }
    }

    private fun read(uri: Uri) = context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }

    @Test
    fun aFileIsSavedWhereTheUserWants() {
        val place = document("saved.txt")
        test(Intent.ACTION_CREATE_DOCUMENT, Intent().setData(place)) { screen ->
            assertTrue(screen.save(file("answer")))
        }
        assertEquals("answer", read(place))
        test(Intent.ACTION_CREATE_DOCUMENT, null) { screen -> assertFalse(screen.save(file("answer"))) }
    }

    @Test
    fun aPlaceThatTakesNothingIsAFailure() =
        test(Intent.ACTION_CREATE_DOCUMENT, Intent().setData("content://nobody/a".toUri())) { screen ->
            val failure = try {
                screen.save(file("answer"))
                null
            } catch (failure: IOException) {
                failure
            }
            assertNotNull(failure)
        }

    @Test
    fun pickedFilesAreCopied() {
        val picks = listOf("one", "two").map { text ->
            document("$text.txt").also { uri ->
                context.contentResolver.openOutputStream(uri)?.use { it.write(text.encodeToByteArray()) }
            }
        }
        val answer = Intent()
        answer.clipData = ClipData.newRawUri("", picks[0]).apply { addItem(ClipData.Item(picks[1])) }
        test(Intent.ACTION_OPEN_DOCUMENT, answer) { screen ->
            val picked = screen.pick(Source.Files, folder)
            assertEquals(listOf("one", "two"), picked.files.map { it.file.readText() })
        }
    }

    @Test
    fun onlyOneScreenOpensAtATime() = test(Intent.ACTION_OPEN_DOCUMENT, null) { screen ->
        val first = async { screen.pick(Source.Files, folder) }
        yield()
        assertFalse(screen.save(file("answer")))
        assertTrue(first.await().files.isEmpty())
    }

    @Test
    fun nothingOpensWhileTheUserIsElsewhere() {
        lateinit var activity: ComponentActivity
        scenario.onActivity { activity = it }
        scenario.moveToState(Lifecycle.State.STARTED)
        onMain { _: CoroutineScope -> assertFalse(SystemFileScreen(activity).open(file("answer"))) }
    }
}

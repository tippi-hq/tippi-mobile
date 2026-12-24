package dev.tippi.mobile.files

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import dev.tippi.mobile.R
import dev.tippi.mobile.web.PageMessage
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The system's own pickers, and the user's other apps. */
class SystemFileScreen(private val activity: ComponentActivity) : FileScreen {
    override suspend fun pick(source: PageMessage.Source, folder: File): Picked = when (source) {
        PageMessage.Source.Photos -> copy(
            ask(
                ActivityResultContracts.PickMultipleVisualMedia(),
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)), folder)
        PageMessage.Source.Files -> copy(ask(ActivityResultContracts.OpenMultipleDocuments(), arrayOf("*/*")), folder)
        PageMessage.Source.Camera -> takePhoto(folder)
    }

    private suspend fun copy(uris: List<Uri>?, folder: File): Picked {
        val files = mutableListOf<LocalFile>()
        val unreadable = mutableListOf<String>()
        for (uri in uris.orEmpty()) {
            try {
                files += activity.copyIn(uri, folder)
            } catch (_: IOException) {
                unreadable += uri.lastPathSegment.orEmpty()
            }
        }
        return Picked(files, unreadable)
    }

    private suspend fun takePhoto(folder: File): Picked {
        // Android asks this of an app that also uses the camera itself.
        if (ask(ActivityResultContracts.RequestPermission(), Manifest.permission.CAMERA) != true) {
            say(activity.getString(R.string.pairing_camera_denied))
            return Picked()
        }
        val name = "Photo ${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss"))}.jpg"
        val file = try {
            LocalFile(LocalFile.place(name, folder), name, "image/jpeg")
        } catch (_: IOException) {
            return Picked(unreadable = listOf(name))
        }
        if (ask(ActivityResultContracts.TakePicture(), address(file.file)) == true) return Picked(listOf(file))
        file.delete()
        return Picked()
    }

    override fun open(file: LocalFile): Boolean {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(address(file.file), file.type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return try {
            activity.startActivity(view)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    override suspend fun save(file: LocalFile): Boolean {
        val place = ask(ActivityResultContracts.CreateDocument(file.type), file.name) ?: return false
        withContext(Dispatchers.IO) {
            try {
                val out = activity.contentResolver.openOutputStream(place, "wt") ?: throw IOException()
                out.use { to -> file.file.inputStream().use { it.copyTo(to) } }
            } catch (failure: RuntimeException) {
                // Whatever the app that keeps the files throws gets here.
                throw IOException(failure)
            }
        }
        return true
    }

    override fun sayUnreadable(names: List<String>) =
        say(activity.getString(R.string.files_unreadable, names.joinToString()))

    private fun say(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    /** An address that only the app it is given to can read. */
    private fun address(file: File) = FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)

    /** Opens one of the system's screens and waits for its answer. Null if this phone has no such screen. */
    private suspend fun <Question, Answer> ask(
        screen: ActivityResultContract<Question, Answer>, question: Question,
    ): Answer? {
        val answer = CompletableDeferred<Answer?>()
        val key = UUID.randomUUID().toString()
        val launcher = activity.activityResultRegistry.register(key, screen) { answer.complete(it) }
        return try {
            launcher.launch(question)
            answer.await()
        } catch (_: ActivityNotFoundException) {
            null
        } finally {
            launcher.unregister()
        }
    }
}

package dev.tippi.mobile

import android.app.Application
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.machines.LockedFile
import dev.tippi.mobile.machines.Machines
import dev.tippi.mobile.machines.Phone
import kotlinx.coroutines.MainScope

class TippiApp : Application() {
    /** Null if the keys can't be read. Starting over instead would lose every pairing. */
    var phone by mutableStateOf<Phone?>(null)
        private set

    /** Reads the keys, unless that has already worked. */
    fun openPhone() {
        if (phone != null) return
        phone = try {
            val machines = Machines(LockedFile(noBackupFilesDir.resolve("machines")))
            val name = Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
            Phone(MainScope(), machines, name ?: Build.MODEL)
        } catch (_: LinkException) {
            null
        }
    }
}

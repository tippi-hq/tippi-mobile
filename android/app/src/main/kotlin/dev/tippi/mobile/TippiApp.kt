package dev.tippi.mobile

import android.app.Application
import android.os.Build
import android.provider.Settings
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.machines.LockedFile
import dev.tippi.mobile.machines.Machines
import dev.tippi.mobile.machines.Phone
import kotlinx.coroutines.MainScope

class TippiApp : Application() {
    /** Null if the keys can't be read. Starting over instead would lose every pairing. */
    val phone: Phone? by lazy {
        try {
            val machines = Machines(LockedFile(noBackupFilesDir.resolve("machines")))
            val name = Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
            Phone(MainScope(), machines, name ?: Build.MODEL)
        } catch (_: LinkException) {
            null
        }
    }
}

package dev.tippi.mobile

import android.app.Application
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.tippi.mobile.files.PickedFiles
import dev.tippi.mobile.files.SharedInbox
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.machines.LockedFile
import dev.tippi.mobile.machines.Machines
import dev.tippi.mobile.machines.Phone
import dev.tippi.mobile.push.Google
import dev.tippi.mobile.push.Notices
import dev.tippi.mobile.push.PushRelay
import dev.tippi.mobile.push.SystemBoard
import dev.tippi.mobile.push.WakeKeys
import kotlinx.coroutines.MainScope

class TippiApp : Application() {
    /** Null if the keys can't be read. Starting over instead would lose every pairing. */
    var phone by mutableStateOf<Phone?>(null)
        private set

    /** There as soon as the phone is. */
    var notices: Notices? = null
        private set

    private val scope = MainScope()
    val picked by lazy { PickedFiles(cacheDir.resolve("files")) }
    val inbox by lazy { SharedInbox(this, scope, picked) }

    /** Reads the keys, unless that has already worked. */
    fun openPhone() {
        if (phone != null) return
        val machines = try {
            Machines(LockedFile(noBackupFilesDir.resolve("machines")))
        } catch (_: LinkException) {
            return
        }
        val name = Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
        val phone = Phone(scope, machines, name ?: Build.MODEL)
        val google = Google(this)
        val wakeKeys = WakeKeys(phone, PushRelay(google::prove))
        notices = Notices(this, scope, phone, wakeKeys, SystemBoard(this), google::register)
        this.phone = phone
    }
}

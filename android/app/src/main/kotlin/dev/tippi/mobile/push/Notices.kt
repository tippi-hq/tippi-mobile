package dev.tippi.mobile.push

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.machines.Phone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Notifications, as far as the app itself is concerned: whether they are allowed, what a push leads to, and
 * opening the chat of one that is tapped. [register] has Google answer with a token, through [use].
 */
class Notices(
    private val context: Context, private val scope: CoroutineScope, private val phone: Phone,
    private val wakeKeys: WakeKeys, private val board: NoticeBoard, private val register: () -> Unit,
) {
    enum class Permission { Granted, Denied, Undetermined }

    data class VisibleChat(val machine: DeviceID, val chat: String)

    /** A chat that a tapped notification is about, until it is opened. */
    var wanted by mutableStateOf<NoticeOrigin?>(null)

    /** The chat on screen, which needs no notifications. */
    var visible: VisibleChat? = null
        set(value) {
            if (field == value) return
            field = value
            clearVisible()
        }

    // Permission

    /** Has Android ask the user. Only a screen can, so there is none while the app isn't open. */
    var onAsk: (() -> Unit)? = null
    private var asking: CompletableDeferred<Unit>? = null
    private val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val permission: Permission
        get() = when {
            context.getSystemService(NotificationManager::class.java).areNotificationsEnabled() ->
                Permission.Granted
            mayAsk && !settings.getBoolean(HAS_ASKED, false) -> Permission.Undetermined
            else -> Permission.Denied
        }

    /** Before Android 13 nobody is asked, and notifications are allowed until the user turns them off. */
    private val mayAsk
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED

    /** Has Android ask the user, unless it has already. */
    suspend fun request(): Permission {
        val ask = onAsk
        if (permission == Permission.Undetermined && ask != null) {
            // Asked while the question is open, Android would take it for a no.
            val answered = asking ?: CompletableDeferred<Unit>().also {
                asking = it
                ask()
            }
            answered.await()
        }
        // The page is waiting for the answer, and this can take a while.
        scope.launch { arrange() }
        return permission
    }

    /** The user has answered Android's question. */
    fun setAnswered() {
        settings.edit { putBoolean(HAS_ASKED, true) }
        asking?.complete(Unit)
        asking = null
    }

    fun openSettings() = context.startActivity(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    // Being woken

    /** Brings everything up to date when the app comes on screen, or is paired with another machine. */
    suspend fun arrange() {
        clearUnpaired()
        val permission = permission
        if (permission == Permission.Undetermined) return
        // Allowed in the phone's settings instead: turning it off there is then a no as well.
        if (permission == Permission.Granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setAnswered()
        wakeKeys.isAllowed = permission == Permission.Granted
        // The token is a new one now and then. Until something is paired, Google needn't know of this phone.
        if (wakeKeys.isAllowed && phone.machines.all.isNotEmpty()) register()
        settle()
    }

    suspend fun use(token: String) {
        wakeKeys.token = token
        // This may be the first thing the app hears after it was started for it.
        wakeKeys.isAllowed = permission == Permission.Granted
        settle()
    }

    /** Whoever waits for this may have to stop waiting, but it goes on. */
    private suspend fun settle() = scope.launch { wakeKeys.settle() }.join()

    // What is shown

    /** One at a time, or a slow machine's old news could bring back what has been taken away since. */
    private val turn = Mutex()

    /** The user is here now: takes back what is over, and what only said that there is news. */
    suspend fun tidyUp() = turn.withLock {
        removeUnnamed()
        clearVisible()
        val all = phone.news(phone.machines.all)
        board.update(all, isOnlyMachine = true)
        for ((machine, news) in all) phone.setTold(emptyList(), news.withdrawn, machine.id)
    }

    /** A push came. It says nothing itself, so this asks the machines what there is to tell. */
    suspend fun showNews() = turn.withLock { phone.visit { showWhatIsNew() } }

    private suspend fun showWhatIsNew() {
        val paired = phone.machines.all
        val all = phone.news(paired)
        val new = board.update(all, paired.size == 1)
        for (notice in new) if (!isVisible(notice.origin)) board.add(notice)
        when {
            all.size == paired.size -> removeUnnamed()
            new.isEmpty() -> board.addUnnamed()
        }
        coroutineScope {
            for ((machine, news) in all) {
                launch { phone.setTold(news.notices.map { it.id }, news.withdrawn, machine.id) }
            }
        }
    }

    private fun isVisible(origin: NoticeOrigin) =
        phone.isOnScreen && visible == VisibleChat(origin.machine, origin.chat.sessionId)

    private fun clearVisible() = remove { it.about?.let(::isVisible) ?: false }

    /** A machine that isn't paired any more can't take them back itself. */
    private fun clearUnpaired() {
        val paired = phone.machines.all.map { it.id }
        remove { it.about != null && it.about.machine !in paired }
    }

    private fun removeUnnamed() = remove { it.about == null }

    private fun remove(which: (ShownNotice) -> Boolean) {
        val ids = board.shown().filter(which).map { it.id }
        if (ids.isNotEmpty()) board.remove(ids)
    }

    private companion object {
        const val HAS_ASKED = "has asked for notifications"
    }
}

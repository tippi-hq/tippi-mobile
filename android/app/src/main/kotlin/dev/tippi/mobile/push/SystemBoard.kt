package dev.tippi.mobile.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.tippi.mobile.MainActivity
import dev.tippi.mobile.R

/** Android's own notifications. */
class SystemBoard(private val context: Context) : NoticeBoard {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        // The user can turn either of them off, or change its sound, in the phone's settings.
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(
                    URGENT, context.getString(R.string.notices_urgent), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(
                    NEWS, context.getString(R.string.notices_news), NotificationManager.IMPORTANCE_DEFAULT)))
    }

    // Android adds one of its own when there are many. Removing that would remove them all.
    override fun shown() = manager.activeNotifications.mapNotNull {
        val origin = NoticeOrigin.of(it.notification.extras)
        if (origin != null || it.tag == UNNAMED) ShownNotice(it.tag, origin) else null
    }

    override fun add(notice: ReadyNotice) {
        val open = Intent(MainActivity.SHOW_CHAT).setClass(context, MainActivity::class.java)
            .putExtras(notice.origin.toBundle())
        val channel = if (notice.isUrgent) URGENT else NEWS
        show(notice.id, channel, open) {
            setContentTitle(notice.title).setContentText(notice.body).setSubText(notice.machine)
                .setStyle(Notification.BigTextStyle().bigText(notice.body)).addExtras(notice.origin.toBundle())
        }
    }

    override fun addUnnamed() = show(UNNAMED, NEWS, Intent(context, MainActivity::class.java)) {
        setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.notices_unnamed))
    }

    override fun remove(ids: List<String>) = ids.forEach { manager.cancel(it, 0) }

    private fun show(id: String, channel: String, open: Intent, fill: Notification.Builder.() -> Unit) {
        // Without an identifier of its own, Android would take the intents of two notices for the same one.
        // A new notice can have the ID of an old one, and lead elsewhere.
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val tap = PendingIntent.getActivity(context, 0, open.setIdentifier(id), flags)
        val notification = Notification.Builder(context, channel).setSmallIcon(R.drawable.notice)
            .setContentIntent(tap).setAutoCancel(true).apply(fill).build()
        // Does nothing if the user doesn't allow it.
        manager.notify(id, 0, notification)
    }

    private companion object {
        const val URGENT = "urgent"
        const val NEWS = "news"
        const val UNNAMED = "unnamed"
    }
}

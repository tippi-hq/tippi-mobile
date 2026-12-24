package dev.tippi.mobile.push

import android.os.Bundle
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.machines.Machine

/** The notifications this app has on the phone. */
interface NoticeBoard {
    fun shown(): List<ShownNotice>
    fun add(notice: ReadyNotice)

    /** Says only that there is news. There is never more than one of these. */
    fun addUnnamed()
    fun remove(ids: List<String>)
}

/** A notification as the phone shows it. [about] is null if it says only that there is news. */
class ShownNotice(val id: String, val about: NoticeOrigin?)

/** Which notice a notification shows, and what it opens. */
class NoticeOrigin(val machine: DeviceID, val notice: String, val chat: ChatPlace) {
    fun toBundle() = Bundle().apply {
        putString(MACHINE, machine.text)
        putString(NOTICE, notice)
        putString(SESSION, chat.sessionId)
        putString(FOCUS, chat.focusId)
    }

    companion object {
        private const val MACHINE = "machine"
        private const val NOTICE = "notice"
        private const val SESSION = "session"
        private const val FOCUS = "focus"

        /** Returns null if this app didn't make it. Any other app can send one, so it only names a chat. */
        fun of(bundle: Bundle?): NoticeOrigin? = try {
            val machine = bundle?.getString(MACHINE)?.let(DeviceID::parse)
            val notice = bundle?.getString(NOTICE)
            val chat = bundle?.getString(SESSION)?.let { ChatPlace.of(it, bundle.getString(FOCUS)) }
            if (machine == null || notice == null || chat == null) null else NoticeOrigin(machine, notice, chat)
        } catch (_: RuntimeException) {
            // Which one it is for contents that can't be read depends on the version of Android.
            null
        }
    }
}

/** A notice, ready to be shown. [machine] is left out if there is only one, because it then says nothing. */
class ReadyNotice(
    val origin: NoticeOrigin, val title: String, val body: String, val machine: String?, val isUrgent: Boolean,
) {
    /** The same whenever a machine repeats it, so that a repeated one takes the place of the first. */
    val id get() = "${origin.machine.text} ${origin.notice}"

    companion object {
        private const val LONGEST_TITLE = 200
        private const val LONGEST_BODY = 1000

        fun of(notice: Notice, from: Machine, isOnlyMachine: Boolean) = ReadyNotice(
            NoticeOrigin(from.id, notice.id, notice.chat), notice.title.take(LONGEST_TITLE),
            notice.body.take(LONGEST_BODY), from.name.takeIf { !isOnlyMachine },
            isUrgent = notice.urgency == "time-sensitive")
    }
}

/** Takes back what is over. Returns the notices that aren't on the phone yet. */
fun NoticeBoard.update(all: List<Pair<Machine, News>>, isOnlyMachine: Boolean): List<ReadyNotice> {
    val (over, kept) = shown().filter { it.about != null }.partition { old ->
        all.any { (machine, news) -> machine.id == old.about?.machine && old.about.notice in news.withdrawn }
    }
    if (over.isNotEmpty()) remove(over.map { it.id })
    return all.flatMap { (machine, news) -> news.notices.map { ReadyNotice.of(it, machine, isOnlyMachine) } }
        .filter { new -> kept.none { it.id == new.id } }
}

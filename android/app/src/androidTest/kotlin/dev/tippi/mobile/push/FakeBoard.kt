package dev.tippi.mobile.push

import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.machines.PhoneBench

/** The notifications on a pretend phone. */
class FakeBoard : NoticeBoard {
    val all = mutableListOf<ReadyNotice>()
    var added = 0
        private set
    var hasUnnamed = false
        private set
    val bodies get() = all.map { it.body }

    override fun shown() =
        all.map { ShownNotice(it.id, it.origin) } + if (hasUnnamed) listOf(ShownNotice("unnamed", null)) else emptyList()

    override fun add(notice: ReadyNotice) {
        all += notice
        added += 1
    }

    override fun addUnnamed() {
        hasUnnamed = true
    }

    override fun remove(ids: List<String>) {
        all.removeAll { it.id in ids }
        if ("unnamed" in ids) hasUnnamed = false
    }
}

/** Notifications for the phone on this bench, with a relay that agrees to everything. */
fun PhoneBench.notices(
    board: NoticeBoard = FakeBoard(), wakeKeys: WakeKeys = WakeKeys(phone, PushRelay({ "proof" }) { _, _ -> 204 }),
    register: () -> Unit = {},
) = Notices(
    InstrumentationRegistry.getInstrumentation().targetContext, scope, phone, wakeKeys, board, register)

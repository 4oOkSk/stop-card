package io.github.user4ooksk.stopcard.ui.activity

import io.github.user4ooksk.stopcard.model.StopEvent
import io.github.user4ooksk.stopcard.model.StopReason
import io.github.user4ooksk.stopcard.policy.EntryKind

internal data class WakeEntry(val kind: EntryKind, val caller: String?)

private val entryKinds = EntryKind.entries.associateBy { it.name.lowercase() }

internal fun StopEvent.wakeEntry(): WakeEntry? {
    if (reason != StopReason.BLOCKED && reason != StopReason.OBSERVE) return null
    val kind = entryKinds[detail.substringBefore(':')] ?: return null
    val caller = detail.splitToSequence(';').drop(1).map { it.trim() }
        .firstOrNull { it.startsWith("from=") }?.substringAfter('=')?.trim()
        ?.takeIf { it.isNotEmpty() && it != "unknown_or_system" }
    return WakeEntry(kind, caller)
}

private data class EventFoldKey(val packageName: String, val reason: StopReason, val wake: WakeEntry?)

internal data class FoldedEvent(val event: StopEvent, val count: Int)

/** Consecutive matches within one hour of the newest event become one row. */
internal fun foldEvents(events: List<StopEvent>): List<FoldedEvent> {
    val rows = ArrayList<FoldedEvent>()
    var previous: EventFoldKey? = null
    for (event in events) {
        val key = EventFoldKey(event.packageName, event.reason, event.wakeEntry())
        val last = rows.lastOrNull()
        if (last != null && key == previous && last.event.time - event.time < 60 * 60_000L) {
            rows[rows.lastIndex] = last.copy(count = last.count + 1)
        } else {
            rows += FoldedEvent(event, 1)
        }
        previous = key
    }
    return rows
}

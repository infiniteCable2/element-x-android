// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

/** One instance per room, device and thread. Accessed on the UI dispatcher only. */
internal class ProgressLedger {
    private data class Entry(val phase: ProgressPhase, val since: Long, val received: Long, val observedAt: Long)

    private val latest = linkedMapOf<Pair<String, String>, Entry>()
    private val delivered = linkedSetOf<PhaseId>()

    fun accept(next: ProgressPhase, now: Long) {
        if (next.id in delivered) return
        val key = next.id.request to next.id.turn
        val previous = latest[key]
        val old = previous?.phase
        if (old != null) {
            if (next.id.phase < old.id.phase) return
            if (old.state.terminal && old.state != WorkState.SEALED) return
            if (old.id == next.id) {
                if (old.anchor != next.anchor || next.revision < old.revision) return
                if (next.revision == old.revision && next.copy(durationMs = old.durationMs) != old) return
                if (old.state.terminal) return
            }
        }
        val start = previous?.takeIf { it.phase.id == next.id }?.since ?: now
        latest.remove(key)
        // A lease renewal can replay the same snapshot. Refresh its freshness without resetting the displayed clock.
        val observed = previous?.takeIf { it.phase == next }?.observedAt ?: now
        latest[key] = Entry(next, start, now, observed)
        if (latest.size > 24) latest.remove(latest.keys.first())
    }

    fun delivered(id: PhaseId) {
        delivered.add(id)
        if (delivered.size > 256) delivered.remove(delivered.first())
    }

    /** At most one wakeup for all turns. No polling between the reveal and expiry deadlines. */
    fun nextRefresh(now: Long): Long? = latest.values.mapNotNull { entry ->
        when {
            entry.phase.state.terminal || entry.phase.id in delivered -> null
            now < entry.since + 600 && entry.phase.state != WorkState.WAITING -> entry.since + 600
            now < entry.received + STALE_MS -> entry.received + STALE_MS
            else -> null
        }
    }.minOrNull()

    fun visible(now: Long): Map<String, List<ProgressPhase>> = latest.values.mapNotNull { entry ->
        val phase = entry.phase
        when {
            phase.id in delivered -> null
            phase.state == WorkState.COMPLETED || phase.state == WorkState.SEALED -> null
            phase.state.terminal -> phase
            now - entry.received >= STALE_MS -> phase.copy(state = WorkState.STALE)
            now - entry.since < 600 && phase.state != WorkState.WAITING -> null
            else -> phase.copy(observedAt = entry.observedAt)
        }
    }.groupBy { it.anchor }
}

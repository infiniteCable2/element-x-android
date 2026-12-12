// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

/** One instance per room, device and thread. Accessed on the UI dispatcher only. */
internal class ProgressLedger {
    private data class Entry(val phase: ProgressPhase, val since: Long, val received: Long, val observedAt: Long)

    private val latest = linkedMapOf<Pair<String, String>, Entry>()
    private val resolved = linkedMapOf<PhaseId, ProgressPhase>()
    private val deliveredThrough = linkedMapOf<Pair<String, String>, Long>()

    private fun deliveredAlready(id: PhaseId) = id.phase <= (deliveredThrough[id.request to id.turn] ?: 0L)

    fun accept(next: ProgressPhase, now: Long) {
        if (next.subscription != null && next.state.terminal && next.state != WorkState.SEALED) {
            val known = resolved[next.id]
            if (known == null || (next.revision > known.revision && next.anchor == known.anchor && next.state == known.state)) {
                resolved[next.id] = next
                if (resolved.size > 64) resolved.remove(resolved.keys.first())
            }
        }
        if (deliveredAlready(next.id)) return
        val key = next.id.request to next.id.turn
        val previous = latest[key]
        val old = previous?.phase
        if (old != null) {
            if (next.id.phase < old.id.phase) return
            if (old.state.terminal && old.state != WorkState.SEALED) return
            if (old.id == next.id) {
                if (old.anchor != next.anchor || next.revision < old.revision) return
                if (next.revision == old.revision && next.copy(
                        durationMs = old.durationMs, subscription = old.subscription, cancellable = old.cancellable,
                    ) != old
                ) return
                if (old.state.terminal) return
            }
        }
        val start = previous?.takeIf { it.phase.id == next.id }?.since ?: now
        // A lease renewal can replay the same snapshot. Refresh its freshness without resetting the displayed clock.
        val observed = previous?.takeIf { it.phase == next }?.observedAt ?: now
        latest[key] = Entry(next, start, now, observed)
        if (latest.size > 24) {
            val oldestDone = latest.entries.firstOrNull { it.value.phase.state.terminal || deliveredAlready(it.value.phase.id) }
            latest.remove(oldestDone?.key ?: latest.keys.first())
        }
    }

    // A terminal snapshot may arrive after an answer already recorded an unknown tool outcome.
    // It can refine only matching step IDs in that receipt, never reopen or replace the delivered phase.
    fun refine(receipt: ProgressPhase): ProgressPhase {
        val final = resolved[receipt.id] ?: return receipt
        if (final.revision < receipt.revision || final.anchor != receipt.anchor || final.state != receipt.state) return receipt
        val steps = final.steps.associateBy { it.id }
        return receipt.copy(durationMs = receipt.durationMs ?: final.durationMs, steps = receipt.steps.map { step ->
            val update = steps[step.id]
            if (update != null && update.kind == step.kind && update.state.terminal &&
                (step.state == WorkState.UNKNOWN || !step.state.terminal)
            ) update else step
        })
    }

    fun disconnect() {
        latest.entries.removeAll { !it.value.phase.state.terminal }
    }

    // Count even the runs still inside the short reveal delay. A second run makes a generic stop ambiguous.
    fun active(now: Long) = latest.values.mapNotNull { entry ->
        entry.phase.takeIf { it.active && !deliveredAlready(it.id) && now - entry.received < STALE_MS }
    }

    fun finish(request: String, turn: String, cancelled: Boolean) {
        val key = request to turn
        val entry = latest[key]?.takeIf { it.phase.active } ?: return
        val terminal = if (cancelled) WorkState.CANCELLED else WorkState.COMPLETED
        // A control acknowledgement carries no final duration. Do not present an old running sample as the final time.
        latest[key] = entry.copy(phase = entry.phase.copy(state = terminal, cancellable = false, durationMs = null))
    }

    fun delivered(id: PhaseId) {
        val key = id.request to id.turn
        deliveredThrough[key] = maxOf(deliveredThrough[key] ?: 0L, id.phase)
        if (deliveredThrough.size > 256) deliveredThrough.remove(deliveredThrough.keys.first())
    }

    /** At most one wakeup for all turns. No polling between the reveal and expiry deadlines. */
    fun nextRefresh(now: Long): Long? = latest.values.mapNotNull { entry ->
        when {
            entry.phase.state.terminal || deliveredAlready(entry.phase.id) -> null
            now < entry.since + 600 && entry.phase.state != WorkState.WAITING -> entry.since + 600
            now < entry.received + STALE_MS -> entry.received + STALE_MS
            else -> null
        }
    }.minOrNull()

    fun visible(now: Long): Map<String, List<ProgressPhase>> = latest.values.mapNotNull { entry ->
        val phase = entry.phase
        when {
            deliveredAlready(phase.id) -> null
            phase.state == WorkState.COMPLETED || phase.state == WorkState.SEALED -> null
            phase.state.terminal -> phase
            now - entry.received >= STALE_MS -> phase.copy(state = WorkState.STALE)
            now - entry.since < 600 && phase.state != WorkState.WAITING -> null
            else -> phase.copy(observedAt = entry.observedAt)
        }
    }.groupBy { it.anchor }
}

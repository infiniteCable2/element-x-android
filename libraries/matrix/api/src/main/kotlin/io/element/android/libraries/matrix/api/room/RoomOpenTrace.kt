// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.libraries.matrix.api.room

import io.element.android.libraries.matrix.api.core.RoomId

/** Process-local diagnostics. The report only contains fixed stage names, counts and timings. */
object RoomOpenTrace {
    enum class Stage {
        FACTORY, LOCK_ACQUIRED, ROOM_LIST_MISS, ROOM_LOOKUP, ROOM_INFO, TIMELINE, NAVIGATE,
        FIRST_LAYOUT, LIVE_RECEIVED, SHIELD, METADATA, PROJECTION,
    }

    enum class Mode { NORMAL, NO_LIST_ACTIVITY, NO_LIVE, NO_HISTORY }

    @Volatile
    var sink: ((String) -> Unit)? = null

    val scenario = kotlinx.coroutines.flow.MutableStateFlow(Mode.NORMAL)
    val mode: Mode get() = scenario.value

    private class Sample(val room: RoomId, val assistant: Boolean, val scenario: Mode) {
        val start = System.nanoTime()
        val stages = linkedMapOf<Stage, Long>()
        val totals = linkedMapOf<Stage, Pair<Int, Long>>()
    }

    @Volatile
    private var sample: Sample? = null

    private val recent = ArrayDeque<String>()
    private var probe: Any? = null

    /** A short, explicit system dump session. Keep only the rendered timings for prior rooms. */
    @Synchronized
    fun beginProbe(): () -> Unit {
        if (sink != null && probe == null) return {}
        val active = Any()
        probe = active
        recent.clear()
        sample = null
        sink = {}
        return { synchronized(this) { if (probe === active) endProbe() } }
    }

    @Synchronized
    fun endProbe() {
        if (probe == null) return
        sink = null
        probe = null
        sample = null
        recent.clear()
    }

    @Synchronized
    fun probeReport(): String = (recent.toList() + report()).joinToString("\n")

    fun start(room: RoomId, assistant: Boolean) {
        if (sink == null) return
        synchronized(this) {
            if (sink == null) return
            if (probe != null && sample != null) {
                if (recent.size >= 11) recent.removeFirst()
                recent.addLast(report())
            }
            sample = Sample(room, assistant, mode)
        }
    }

    fun mark(stage: Stage, room: RoomId? = null) {
        val current = sample ?: return
        if (room != null && current.room != room) return
        val us = (System.nanoTime() - current.start) / 1000
        if (us > 30_000_000) return
        if (stage == Stage.FIRST_LAYOUT && synchronized(current) { Stage.NAVIGATE !in current.stages }) return
        synchronized(current) {
            if (stage in current.stages) return
            current.stages[stage] = us
        }
        sink?.invoke("$stage +$us us")
    }

    fun <T> timed(stage: Stage, block: () -> T): T {
        val current = sample ?: return block()
        val start = System.nanoTime()
        if (start - current.start > 30_000_000_000L) return block()
        val result = block()
        val us = (System.nanoTime() - start) / 1000
        synchronized(current) {
            val (count, time) = current.totals[stage] ?: (0 to 0L)
            current.totals[stage] = count + 1 to time + us
        }
        return result
    }

    fun report(): String {
        val current = sample ?: return "—"
        return synchronized(current) {
            buildString {
                appendLine(if (current.assistant) "Assistant" else "Chat")
                appendLine(current.scenario.name)
                current.stages.forEach { (stage, us) -> appendLine("$stage   +${us / 1000.0} ms") }
                current.totals.forEach { (stage, pair) -> appendLine("$stage   ${pair.first} ×  Σ ${pair.second / 1000.0} ms") }
            }
        }
    }
}

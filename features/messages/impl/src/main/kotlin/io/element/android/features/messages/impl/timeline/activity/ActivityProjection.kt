// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import io.element.android.features.messages.impl.timeline.model.TimelineItem
import io.element.android.features.messages.impl.timeline.model.event.TimelineItemRedactedContent
import io.element.android.features.messages.impl.timeline.model.virtual.TimelineActivityModel
import io.element.android.libraries.matrix.api.core.UniqueId
import io.element.android.libraries.matrix.api.room.RoomOpenTrace
import io.element.android.libraries.matrix.api.timeline.item.event.MatrixAssistantNotice
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** UI-only rows. Receipt indices, SDK paging and event selections stay in original coordinates. */
internal class ActivityProjection(
    val items: ImmutableList<TimelineItem>,
    private val source: List<Int>? = null,
    private val display: IntArray? = null,
) {
    fun rawIndex(index: Int) = source?.getOrNull(index) ?: index
    fun displayIndex(index: Int) = display?.getOrNull(index) ?: index
}

internal class HistoryEntry(
    val event: TimelineItem.Event,
    val anchor: ProgressProtocol.Anchor?,
    val notice: MatrixAssistantNotice? = null,
)

internal val LocalHistoryEntry = compositionLocalOf<HistoryEntry?> { null }

internal fun inspectAssistantEvent(event: TimelineItem.Event, protocol: ProgressProtocol?): HistoryEntry {
    val trusted = RoomOpenTrace.timed(RoomOpenTrace.Stage.SHIELD) { event.messageShieldProvider(true) == null }
    if (!trusted) return HistoryEntry(event, null)
    return RoomOpenTrace.timed(RoomOpenTrace.Stage.METADATA) {
        val source = event.debugInfo
        val raw = source.originalJson?.takeIf { source.latestEditedJson == null }
        HistoryEntry(event, raw?.let { protocol?.anchor(it) }, raw?.let(MatrixAssistantNotice::fromEventJson))
    }
}

internal class ActivityHistory {
    val entries = mutableStateMapOf<String, HistoryEntry>()

    // Load only composed events, never walk the entire SDK history to fetch decrypted JSON.
    @Composable
    fun read(activity: ChatActivity?, item: TimelineItem): HistoryEntry? {
        val event = item as? TimelineItem.Event ?: return null
        val id = event.eventId?.value ?: return null
        if (RoomOpenTrace.mode == RoomOpenTrace.Mode.NO_HISTORY || activity == null || event.isMine ||
            event.forwarder != null || event.content == TimelineItemRedactedContent ||
            event.senderId.value != activity.route.chat.confirmedAssistantUserId
        ) return null
        val entry = entries[id]?.takeIf { it.event === event }
        LaunchedEffect(activity, event) {
            if (entry != null) return@LaunchedEffect
            val result = withContext(Dispatchers.Default) { inspectAssistantEvent(event, activity.protocol) }
            result.anchor?.summary?.let { activity.delivered(it.id) }
            entries[id] = result
        }
        // While verification is running, prevent the approval renderer from repeating it.
        return entry ?: remember(event) { HistoryEntry(event, null) }
    }

    @Composable
    fun project(activity: ChatActivity?, items: ImmutableList<TimelineItem>): ActivityProjection {
        if (activity == null) return remember(items) { ActivityProjection(items) }
        LaunchedEffect(items) {
            val current = items.filterIsInstance<TimelineItem.Event>().associateBy { it.eventId?.value }
            for ((id, entry) in entries.toMap()) {
                if (entry.event !== current[id]) entries.remove(id)
            }
        }
        val live = activity.phases()
        val known by remember(live) {
            derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
                entries.toMap().filter { (id, entry) -> entry.anchor?.summary != null || id in live }
            }
        }
        return remember(items, known, live) {
            RoomOpenTrace.timed(RoomOpenTrace.Stage.PROJECTION) { projectActivity(items, known, live) }
        }
    }
}

internal fun projectActivity(
    items: ImmutableList<TimelineItem>,
    known: Map<String, HistoryEntry>,
    live: Map<String, List<ProgressPhase>>,
): ActivityProjection {
    if (known.isEmpty() && live.isEmpty()) return ActivityProjection(items)
    val result = ArrayList<TimelineItem>(items.size)
    val source = ArrayList<Int>(items.size)
    val display = IntArray(items.size)
    val rendered = hashSetOf<PhaseId>()
    fun insert(phase: ProgressPhase, index: Int) {
        if (!rendered.add(phase.id)) return
        val id = phase.id
        val key = UniqueId("assistant_${id.turn}_${id.phase}_${id.request}")
        result.add(TimelineItem.Virtual(key, TimelineActivityModel(phase)))
        source.add(index)
    }
    // Element displays newest first in reverseLayout. A live row follows the question, a summary precedes its answer.
    items.forEachIndexed { index, item ->
        val event = item as? TimelineItem.Event
        val id = event?.eventId?.value
        val anchor = id?.let { known[it] }?.takeIf { it.event === event }?.anchor
        val summary = anchor?.summary
        if (id != null && event.forwarder == null && event.content != TimelineItemRedactedContent) {
            for (phase in live[id].orEmpty()) {
                val continuation = anchor != null && phase.after == id && (summary == null ||
                    (summary.state == WorkState.SEALED && summary.id.request == phase.id.request && summary.id.turn == phase.id.turn &&
                        phase.id.phase == summary.id.phase + 1))
                if ((event.isMine && phase.after == null) || continuation) insert(phase, index)
            }
        }
        display[index] = result.size
        result.add(item)
        source.add(index)
        if (summary != null) insert(summary, index)
    }
    return if (items.size == result.size) ActivityProjection(items) else ActivityProjection(result.toImmutableList(), source, display)
}

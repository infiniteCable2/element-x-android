// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.features.messages.impl.timeline.model.TimelineItem
import io.element.android.features.messages.impl.timeline.model.event.TimelineItemRedactedContent
import io.element.android.libraries.matrix.api.timeline.Timeline
import io.element.android.libraries.preferences.api.store.AssistantProgressRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ChatActivity(val route: AssistantProgressRoute, thread: String?) {
    val protocol = ProgressProtocol(route.chat.roomId.value, thread)
    private val ledger = ProgressLedger()
    private var rows by mutableStateOf<Map<String, List<ProgressPhase>>>(emptyMap())
    private val expanded = mutableStateMapOf<PhaseId, Boolean>()

    fun at(id: String) = rows[id].orEmpty()

    fun delivered(id: PhaseId) {
        ledger.delivered(id)
        refresh()
    }

    private fun refresh() {
        rows = ledger.visible(SystemClock.elapsedRealtime())
    }

    suspend fun receive() = coroutineScope {
        var refreshJob: Job? = null
        fun schedule() {
            refreshJob?.cancel()
            refresh()
            refreshJob = launch {
                while (true) {
                    val now = SystemClock.elapsedRealtime()
                    val deadline = ledger.nextRefresh(now) ?: break
                    delay(deadline - now)
                    refresh()
                }
            }
        }
        schedule()
        route.snapshots.mapNotNull { protocol.snapshot(it.json, it.subscription) }
            .flowOn(Dispatchers.Default)
            .collect {
                ledger.accept(it, SystemClock.elapsedRealtime())
                schedule()
            }
    }

    @Composable
    fun Row(phase: ProgressPhase) {
        key(phase.id) {
            ActivityRow(phase, expanded.containsKey(phase.id)) {
                if (expanded.remove(phase.id) == null) {
                    if (expanded.size >= 128) expanded.remove(expanded.keys.first())
                    expanded[phase.id] = true
                }
            }
        }
    }
}

@Composable
internal fun rememberChatActivity(source: Flow<AssistantProgressRoute?>?, mode: Timeline.Mode): ChatActivity? {
    if (source == null) return null
    val owner = LocalLifecycleOwner.current
    var activity by remember(source, mode) { mutableStateOf<ChatActivity?>(null) }
    LaunchedEffect(source, mode, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            source.collectLatest { route ->
                if (route == null) {
                    activity = null
                } else {
                    val current = activity?.takeIf { it.route.chat == route.chat }
                        ?: ChatActivity(route, (mode as? Timeline.Mode.Thread)?.threadRootId?.value)
                    activity = current
                    current.receive()
                }
            }
        }
    }
    return activity
}

@Composable
internal fun ActivityAroundEvent(activity: ChatActivity?, item: TimelineItem, modifier: Modifier, content: @Composable (Modifier) -> Unit) {
    val event = item as? TimelineItem.Event
    val id = event?.eventId?.value
    if (activity == null || id == null || event.forwarder != null || event.content == TimelineItemRedactedContent ||
        (!event.isMine && event.senderId.value != activity.route.chat.confirmedAssistantUserId)
    ) {
        content(modifier)
        return
    }
    val anchor = if (event.isMine) null else key(activity, event) {
        val result by produceState<ProgressProtocol.Anchor?>(null) {
            val valueFromEvent = withContext(Dispatchers.Default) {
                if (event.messageShieldProvider(true) != null) return@withContext null
                val source = event.debugInfo
                source.originalJson?.takeIf { source.latestEditedJson == null }?.let(activity.protocol::anchor)
            }
            if (valueFromEvent != null) {
                valueFromEvent.summary?.let { activity.delivered(it.id) }
                value = valueFromEvent
            }
        }
        result
    }
    val summary = anchor?.summary
    Column(modifier) {
        if (summary != null) activity.Row(summary)
        content(Modifier)
        activity.at(id).forEach { phase ->
            val continuation = anchor != null && phase.after == id && (summary == null ||
                (summary.state == WorkState.SEALED && summary.id.request == phase.id.request && summary.id.turn == phase.id.turn &&
                    phase.id.phase == summary.id.phase + 1))
            if ((event.isMine && phase.after == null) || continuation) {
                activity.Row(phase)
            }
        }
    }
}

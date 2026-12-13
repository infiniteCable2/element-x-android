// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.features.assistant.impl.AssistantActivityLabel
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.room.RoomOpenTrace
import io.element.android.libraries.matrix.api.timeline.Timeline
import io.element.android.libraries.preferences.api.store.AssistantProgressRoute
import io.element.android.libraries.preferences.api.store.AssistantProgressSource
import io.element.android.libraries.preferences.api.store.ProgressQuery
import io.element.android.libraries.preferences.api.store.ProgressStop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal val LocalChatActivity = compositionLocalOf<ChatActivity?> { null }

internal fun StopResult.matches(command: ProgressStop, subscription: String) =
    command.subscription == subscription && command.request == request && command.turn == turn && command.cancelId == id

internal enum class StopFeedback { PENDING, DENIED, UNCONFIRMED }

internal class ChatActivity(val route: AssistantProgressRoute, private val thread: String?, private val scope: CoroutineScope) {
    private data class Attempt(val command: ProgressStop, val at: Long, val feedback: StopFeedback)
    private val stops = mutableStateMapOf<String, Attempt>()
    var quickStop by mutableStateOf<ProgressPhase?>(null)
        private set
    var live by mutableStateOf<List<ProgressPhase>>(emptyList())
        private set
    val protocol = ProgressProtocol(route.chat.roomId.value, thread)
    private val ledger = ProgressLedger()
    private var rows by mutableStateOf<Map<String, List<ProgressPhase>>>(emptyMap())
    private var terminalRevision by mutableStateOf(0)
    private val expanded = mutableStateMapOf<PhaseId, Boolean>()

    suspend fun details(id: PhaseId, step: String, offset: Int): RecordPage? {
        val query = ProgressQuery(id.request, id.turn, thread, id.phase, step, UUID.randomUUID().toString().replace("-", ""), offset)
        val reply = try {
            withTimeoutOrNull(12_000) { route.details(query) } ?: return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        return withContext(Dispatchers.Default) { ExecutionRecord.decode(route.chat.roomId.value, query, reply) }
    }

    fun phases() = rows

    fun feedback(phase: ProgressPhase) = stops[phase.id.turn]?.feedback.takeIf { phase.active }

    fun stopFromComposer(phase: ProgressPhase) {
        val now = SystemClock.elapsedRealtime()
        val current = ledger.active(now).singleOrNull() ?: return
        if (!current.cancellable || current.id != phase.id || current.subscription != phase.subscription) return
        if (feedback(phase) == StopFeedback.PENDING || feedback(phase) == StopFeedback.DENIED) return
        val command = ProgressStop(
            current.subscription ?: return, phase.id.request, phase.id.turn, thread, UUID.randomUUID().toString().replace("-", ""),
        )
        val attempt = Attempt(command, now, StopFeedback.PENDING)
        stops[command.turn] = attempt
        scope.launch {
            val sent = try {
                withTimeoutOrNull(10_000) { route.stop(command) } == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (sent) delay(15_000)
            if (stops[command.turn] == attempt) stops[command.turn] = attempt.copy(feedback = StopFeedback.UNCONFIRMED)
        }
    }

    private fun acknowledge(subscription: String, result: StopResult) {
        val attempt = stops[result.turn] ?: return
        val command = attempt.command
        if (!result.matches(command, subscription)) return
        when (result.status) {
            StopStatus.REQUESTED -> return // The runner may still complete normally.
            StopStatus.DENIED -> stops[result.turn] = attempt.copy(feedback = StopFeedback.DENIED)
            StopStatus.UNAVAILABLE -> stops[result.turn] = attempt.copy(feedback = StopFeedback.UNCONFIRMED)
            else -> ledger.finish(result.request, result.turn, cancelled = result.status == StopStatus.CANCELLED)
        }
    }

    fun delivered(id: PhaseId) {
        ledger.delivered(id)
        refresh()
    }

    private fun refresh() {
        val now = SystemClock.elapsedRealtime()
        rows = ledger.visible(now)
        live = rows.values.flatten().filter { it.active }
        val active = ledger.active(now)
        quickStop = active.singleOrNull()?.takeIf { phase -> phase.cancellable && feedback(phase) != StopFeedback.DENIED && live.any { it.id == phase.id } }
        for ((key, attempt) in stops.toMap()) {
            if (active.none { it.id.turn == key }) stops.remove(key)
            else if (attempt.feedback == StopFeedback.PENDING && now - attempt.at > 25_000) {
                stops[key] = attempt.copy(feedback = StopFeedback.UNCONFIRMED)
            }
        }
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
        route.snapshots.map { envelope ->
            if (!envelope.disconnected) RoomOpenTrace.mark(RoomOpenTrace.Stage.LIVE_RECEIVED, route.chat.roomId)
            val snapshot = protocol.snapshot(envelope.json, envelope.subscription)
            val result = if (snapshot == null && !envelope.disconnected) {
                protocol.stopResult(envelope.json, envelope.subscription)
            } else null
            Triple(envelope, snapshot, result)
        }.flowOn(Dispatchers.Default).collect { (envelope, snapshot, result) ->
            val now = SystemClock.elapsedRealtime()
            val received = envelope.receivedAt ?: now
            when {
                envelope.disconnected -> ledger.disconnect()
                now - received >= STALE_MS -> return@collect
                snapshot != null -> {
                    ledger.accept(snapshot, received)
                    if (snapshot.state.terminal) terminalRevision++
                }
                result != null -> acknowledge(envelope.subscription, result)
                else -> return@collect
            }
            schedule()
        }
    }

    @Composable
    fun Row(phase: ProgressPhase) {
        key(phase.id) {
            val current = if (phase.state.terminal) remember(phase, terminalRevision) { ledger.refine(phase) } else phase
            ActivityRow(current, expanded.containsKey(phase.id), feedback(phase)) {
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
    val scope = rememberCoroutineScope()
    var activity by remember(source, mode) { mutableStateOf<ChatActivity?>(null) }
    LaunchedEffect(source, mode, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            source.collectLatest { route ->
                if (route == null) {
                    activity = null
                } else {
                    val current = activity?.takeIf { it.route.chat == route.chat }
                        ?: ChatActivity(route, (mode as? Timeline.Mode.Thread)?.threadRootId?.value, scope)
                    activity = current
                    if (RoomOpenTrace.mode != RoomOpenTrace.Mode.NO_LIVE) current.receive()
                }
            }
        }
    }
    return activity
}


@ContributesBinding(AppScope::class)
class DefaultAssistantActivityLabel(private val source: AssistantProgressSource) : AssistantActivityLabel {
    @Composable
    override fun title(account: SessionId, room: RoomId): String? {
        val events = remember(account, room) { source.observe(account, room) }
        val visible = rememberChatActivity(events, Timeline.Mode.Live)?.live.orEmpty()
        if (visible.size > 1) return androidx.compose.ui.res.stringResource(
            io.element.android.features.messages.impl.R.string.nova_progress_jobs, visible.size,
        )
        return visible.firstOrNull()?.headline()
    }
}

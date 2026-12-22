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
import io.element.android.features.assistant.api.JobStatus
import io.element.android.features.assistant.api.PersonalWork
import io.element.android.features.assistant.api.WorkView
import io.element.android.features.assistant.impl.AssistantActivityLabel
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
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

    private var work by mutableStateOf(WorkView())
    private val finished = linkedSetOf<String>()
    var tasks by mutableStateOf<List<CurrentJob>>(emptyList())
        private set
    var pinned by mutableStateOf(false)
    var chooseStop by mutableStateOf(false)

    fun annotation(event: String): Int? {
        val item = work.inChat(thread).singleOrNull { it.confirmed && it.event == event } ?: return null
        return when (item.status) {
            JobStatus.JOINED -> io.element.android.features.assistant.impl.R.string.work_added
            JobStatus.UNKNOWN -> io.element.android.features.assistant.impl.R.string.work_unassigned
            else -> null
        }
    }

    private fun finished(turn: String) {
        finished.add(turn)
        if (finished.size > 256) finished.remove(finished.first())
    }

    fun phases() = if (!pinned) rows else rows.mapValues { (_, entries) -> entries.filterNot { it.active } }
        .filterValues { it.isNotEmpty() }

    fun feedback(phase: ProgressPhase) = stops[phase.id.turn]?.feedback.takeIf { phase.active }

    fun stopFromComposer(phase: ProgressPhase, explicit: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (explicit && !chooseStop) return
        if (!explicit && quickStop?.id != phase.id) return
        val current = ledger.active(now).singleOrNull { it.id == phase.id } ?: return
        if (!canStop(current)) return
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
            else -> {
                finished(result.turn)
                ledger.finish(result.request, result.turn, cancelled = result.status == StopStatus.CANCELLED)
            }
        }
    }

    fun canSelectStop(job: CurrentJob): Boolean {
        val phase = job.phase ?: return false
        return tasks.size > 1 && canStop(phase) && feedback(phase) != StopFeedback.PENDING
    }

    private fun canStop(phase: ProgressPhase): Boolean {
        if (work.available && (!work.fresh || work.subscription != phase.subscription)) return false
        return tasks.any { it.phase?.id == phase.id && it.stoppable } && feedback(phase) != StopFeedback.DENIED
    }

    fun delivered(receipt: ProgressPhase) {
        if (receipt.state != WorkState.SEALED) finished(receipt.id.turn)
        ledger.delivered(receipt.id)
        refresh()
    }

    private fun refresh() {
        val now = SystemClock.elapsedRealtime()
        val visible = ledger.visible(now)
        tasks = currentJobs(work, thread, visible.values.flatten(), finished)
        live = tasks.mapNotNull { it.phase }
        val ids = live.mapTo(mutableSetOf()) { it.id }
        rows = visible.mapValues { (_, phases) -> phases.filter { !it.active || it.id in ids } }.filterValues { it.isNotEmpty() }
        val active = ledger.active(now).filter { it.id.turn !in finished }
        quickStop = active.singleOrNull()?.takeIf { tasks.size == 1 && canStop(it) }
        if (tasks.size < 2) chooseStop = false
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
        if (route is PersonalWork) launch {
            route.work.collect { update ->
                if (work.available && (!update.available || update.generation != work.generation || update.subscription != work.subscription)) {
                    ledger.disconnect()
                    stops.clear()
                    if (update.generation != work.generation) finished.clear()
                }
                update.inChat(thread).filter { it.confirmed && (it.status.ended || it.status == JobStatus.JOINED) }.forEach {
                    finished(it.id)
                }
                work = update
                schedule()
            }
        }
        route.snapshots.map { envelope ->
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
                    if (snapshot.state.terminal) {
                        if (snapshot.state != WorkState.SEALED) finished(snapshot.id.turn)
                        terminalRevision++
                    }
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
                    current.receive()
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

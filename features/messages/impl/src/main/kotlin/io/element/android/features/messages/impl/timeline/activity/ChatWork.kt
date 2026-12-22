// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.JobStatus
import io.element.android.features.assistant.api.PersonalJob
import io.element.android.features.assistant.api.WorkView
import io.element.android.features.assistant.impl.WorkLine
import io.element.android.features.assistant.impl.displayTitle
import io.element.android.features.assistant.impl.statusLabel
import io.element.android.features.messages.impl.timeline.model.TimelineItem
import io.element.android.features.messages.impl.timeline.model.event.TimelineItemRedactedContent
import io.element.android.features.assistant.impl.R as WorkR

internal data class CurrentJob(val turn: String, val phase: ProgressPhase?, val job: PersonalJob?) {
    val waiting get() = job?.status == JobStatus.WAITING || job?.status == JobStatus.NEEDS_INPUT || phase?.state == WorkState.WAITING
    val uncertain get() = job?.confirmed == false || job?.status == JobStatus.UNKNOWN
    val stoppable get() = phase?.active == true && phase.cancellable && !uncertain
}

/** A turn may be visible before the first live step, across a comment, or after a fresh login. */
internal fun currentJobs(
    work: WorkView,
    thread: String?,
    phases: List<ProgressPhase>,
    finished: Set<String>,
): List<CurrentJob> {
    val scoped = work.inChat(thread)
    val entries = scoped.associateBy { it.id }
    val result = linkedMapOf<String, CurrentJob>()
    for (phase in phases) {
        val id = phase.id.turn
        val job = entries[id]
        if (job != null && (job.event != phase.id.request || job.status.ended || job.status == JobStatus.JOINED)) continue
        if (id !in finished && (phase.active || phase.state == WorkState.SEALED && job?.active == true)) {
            result[id] = CurrentJob(id, phase.takeIf { it.active }, job)
        }
    }
    for (job in scoped) {
        if (job.id !in finished && (job.status.current || job.status == JobStatus.UNKNOWN)) {
            result.putIfAbsent(job.id, CurrentJob(job.id, null, job))
        }
    }
    return result.values.toList()
}

@Composable
private fun CurrentJob.label(): String = phase?.headline() ?: job?.title ?: job?.displayTitle() ?: stringResource(WorkR.string.work_running)

@Composable
internal fun WithWorkReceipt(item: TimelineItem, content: @Composable () -> Unit) {
    val event = item as? TimelineItem.Event
    val annotation = if (event != null && event.isMine && event.forwarder == null && event.content != TimelineItemRedactedContent) {
        event.eventId?.let { LocalChatActivity.current?.annotation(it.value) }
    } else null
    if (annotation == null) {
        content()
        return
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = androidx.compose.ui.Alignment.End) {
        content()
        WorkReceipt(annotation)
    }
}

@Composable
private fun WorkReceipt(annotation: Int) {
    Text(
        stringResource(annotation), Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        style = ElementTheme.typography.fontBodySmRegular, color = ElementTheme.colors.textSecondary,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CurrentWorkStrip() {
    val activity = LocalChatActivity.current ?: return
    val tasks = activity.tasks
    if (tasks.isEmpty()) return
    DisposableEffect(activity) {
        activity.pinned = true
        onDispose { activity.pinned = false }
    }
    var opened by remember(activity) { mutableStateOf(false) }
    var selected by remember(activity) { mutableStateOf<String?>(null) }
    val first = tasks.first()
    val waiting = tasks.count { it.waiting }
    val title = when {
        tasks.any { it.uncertain } -> stringResource(WorkR.string.work_uncertain)
        tasks.size > 1 -> stringResource(WorkR.string.work_jobs, tasks.size)
        else -> first.label()
    }
    val subtitle = when {
        tasks.size > 1 && waiting > 0 -> pluralStringResource(WorkR.plurals.work_waiting_count, waiting, waiting)
        tasks.size == 1 && first.waiting -> first.job?.let { stringResource(it.statusLabel()) }
        else -> null
    }
    WorkLine(listOfNotNull(title, subtitle).joinToString(" · "), null, tasks.any { !it.waiting && !it.uncertain }, compact = true) {
        selected = tasks.singleOrNull()?.turn
        opened = true
    }
    if (!opened && !activity.chooseStop) return
    ModalBottomSheet(
        onDismissRequest = {
            opened = false
            activity.chooseStop = false
            selected = null
        },
        containerColor = ElementTheme.colors.bgCanvasDefault,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            val current = tasks.firstOrNull { it.turn == selected }
            if (current == null) {
                for (entry in tasks) {
                    WorkLine(entry.label(), entry.job?.let { stringResource(it.statusLabel()) }, !entry.waiting && !entry.uncertain) {
                        selected = entry.turn
                    }
                }
            } else {
                if (tasks.size > 1) TextButton(onClick = { selected = null }) { Text(stringResource(WorkR.string.work_back)) }
                val phase = current.phase
                if (phase != null && !current.uncertain) {
                    var expanded by remember(phase.id) { mutableStateOf(true) }
                    ActivityRow(phase, expanded, activity.feedback(phase)) { expanded = !expanded }
                    if (activity.chooseStop && activity.canSelectStop(current)) {
                        TextButton(onClick = {
                            activity.stopFromComposer(phase, explicit = true)
                            selected = null
                            activity.chooseStop = false
                            opened = false
                        }) { Text(stringResource(WorkR.string.work_stop)) }
                    }
                } else {
                    Text(current.label(), Modifier.padding(horizontal = 16.dp), style = ElementTheme.typography.fontBodyMdMedium)
                    current.job?.let { Text(stringResource(it.statusLabel()), Modifier.padding(16.dp)) }
                }
            }
        }
    }
}

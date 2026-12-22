// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.assistant.api.JobStatus
import io.element.android.features.assistant.api.PersonalJob
import io.element.android.features.assistant.api.WorkSource
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.core.EventId
import io.element.android.libraries.matrix.api.core.MatrixPatterns
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.ThreadId
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

internal enum class WorkTab(val label: Int) {
    Active(R.string.work_active), Input(R.string.work_input), Planned(R.string.work_planned), Ended(R.string.work_ended);

    companion object {
        fun of(job: PersonalJob?): WorkTab = when {
            job == null || !job.confirmed -> Active
            job.status == JobStatus.NEEDS_INPUT -> Input
            job.status == JobStatus.SCHEDULED -> Planned
            job.status.ended -> Ended
            else -> Active
        }
    }
}

internal fun workOrder(jobs: List<PersonalJob>, tab: WorkTab): List<PersonalJob> {
    val filtered = jobs.filter { it.status != JobStatus.JOINED && WorkTab.of(it) == tab }
    val ordered = linkedMapOf<String, PersonalJob>()
    fun insert(job: PersonalJob) {
        if (ordered.putIfAbsent(job.id, job) == null) filtered.filter { it.parent == job.id }.forEach(::insert)
    }
    filtered.filter { row -> filtered.none { it.id == row.parent } }.forEach(::insert)
    filtered.forEach(::insert)
    return ordered.values.toList()
}

@Composable
fun WorkPage(
    client: MatrixClient,
    initialRoom: RoomId?,
    initialJob: String?,
    back: () -> Unit,
    open: (RoomId, EventId, ThreadId?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val account = client.sessionId
    val bindings = remember(context) { context.bindings<AssistantConsoleBindings>() }
    val navigation by remember(account) { bindings.workDirectory().navigation(account) }.collectAsState(null)
    val rooms by client.roomListService.allRooms.summaries.collectAsState(initial = emptyList())
    val choices = workRooms(account, navigation, rooms, bindings.workSource())
    var selected by rememberSaveable(account.value) { mutableStateOf(initialRoom?.value ?: navigation?.main?.roomId?.value) }
    val room = choices.firstOrNull { it.id.value == selected }
        ?: choices.firstOrNull { it.id == navigation?.main?.roomId && selected == null }
        ?: choices.firstOrNull().takeIf { selected == null }
    Surface(modifier.fillMaxSize(), color = ElementTheme.colors.bgCanvasDefault) {
        Column(Modifier.safeDrawingPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back) {
                    Icon(CompoundIcons.ArrowLeft(), contentDescription = stringResource(R.string.work_back))
                }
                Text(stringResource(R.string.work_all), style = ElementTheme.typography.fontHeadingSmMedium)
            }
            if (choices.size > 1 || room == null && choices.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    choices.forEach { option ->
                        FilterChip(selected = room == option, onClick = { selected = option.id.value }, label = { Text(option.name) })
                    }
                }
            } else if (room != null) {
                Text(room.name, modifier = Modifier.padding(horizontal = 16.dp), color = ElementTheme.colors.textSecondary)
            }
            if (room == null) {
                Text(stringResource(R.string.work_not_available), Modifier.padding(16.dp))
            } else {
                val chat = navigation?.chats?.get(room.id) ?: return@Column
                key(account, room.id, chat.confirmedAssistantDeviceId, chat.confirmedAssistantUserId) {
                    val inbox = remember(bindings) { bindings.assistantInbox() }
                    val state by inbox.state.collectAsState()
                    val needsInput = room.view.jobs.any { it.confirmed && it.status == JobStatus.NEEDS_INPUT }
                    LaunchedEffect(needsInput, account) {
                        if (needsInput && navigation?.main?.hasSameConfirmedAssistantAs(chat) == true) inbox.refresh(account)
                    }
                    val target = state.target
                    val canReview = needsInput && !state.unavailable && target != null && target.account == account && target.room == room.id &&
                        target.peer.value == chat.confirmedAssistantUserId && target.device.value == chat.confirmedAssistantDeviceId &&
                        state.items?.let { it.approvals.isNotEmpty() || it.questions.isNotEmpty() } == true
                    WorkList(
                        room, initialJob.takeIf { room.id == initialRoom },
                        review = if (canReview) ({ AssistantConsoleNavigation.open(context, account) }) else null,
                        open = open,
                    )
                }
            }
        }
    }
}

private fun date(time: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time))

@Composable
private fun WorkList(
    room: WorkRoom,
    focus: String?,
    review: (() -> Unit)?,
    open: (RoomId, EventId, ThreadId?) -> Unit,
) {
    val view = room.view
    val jobs = view.jobs
    var tab by rememberSaveable { mutableStateOf(WorkTab.of(jobs.firstOrNull { it.id == focus })) }
    var expanded by rememberSaveable { mutableStateOf(focus) }
    val shown = remember(jobs, tab) { workOrder(jobs, tab) }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = shown.indexOfFirst { it.id == focus }.coerceAtLeast(0))
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WorkTab.entries.forEach { filter ->
            FilterChip(
                selected = filter == tab,
                onClick = {
                    tab = filter
                    scope.launch { list.scrollToItem(0) }
                },
                label = { Text(stringResource(filter.label)) },
            )
        }
    }
    if (!view.fresh || !view.complete) {
        Text(stringResource(if (view.fresh) R.string.work_partial else R.string.work_uncertain), Modifier.padding(horizontal = 16.dp))
    }
    if (tab == WorkTab.Ended) {
        val stamps = shown.mapNotNull { it.updated }
        Text(
            if (stamps.isEmpty()) stringResource(R.string.work_ended_hint)
            else stringResource(R.string.work_interval, date(stamps.min()), date(stamps.max())),
            Modifier.padding(horizontal = 16.dp), style = ElementTheme.typography.fontBodySmRegular,
        )
    }
    HorizontalDivider(Modifier.padding(top = 8.dp))
    LazyColumn(state = list) {
        if (shown.isEmpty()) item { Text(stringResource(R.string.work_empty), Modifier.padding(16.dp)) }
        items(shown, key = { it.id }) { job ->
            val parent = jobs.firstOrNull { it.id == job.parent }
            Column(Modifier.fillMaxWidth().padding(start = if (parent != null && parent in shown) 20.dp else 0.dp)) {
                val relation = parent?.let { stringResource(R.string.work_child, it.displayTitle()) }
                WorkLine(
                    job.displayTitle(), listOfNotNull(stringResource(job.statusLabel()), relation).joinToString(" · "),
                    job.active && job.status == JobStatus.RUNNING,
                ) { expanded = job.id.takeUnless { expanded == job.id } }
                if (expanded == job.id) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        if (job.title != null) Text(job.copy(title = null).displayTitle())
                        Text(stringResource(job.statusLabel()), color = ElementTheme.colors.textSecondary)
                        job.started?.let { Text(stringResource(R.string.work_started, date(it))) }
                        job.updated?.let { Text(stringResource(R.string.work_updated, date(it))) }
                        job.next?.let { Text(stringResource(R.string.work_next, date(it))) }
                        val event = job.event
                        val thread = job.thread
                        if (job.confirmed && job.status == JobStatus.NEEDS_INPUT && review != null) {
                            TextButton(onClick = review) { Text(stringResource(R.string.work_inbox)) }
                        }
                        if (job.confirmed && job.source == WorkSource.MATRIX && event != null && MatrixPatterns.isEventId(event) &&
                            (thread == null || MatrixPatterns.isThreadId(thread))
                        ) {
                            TextButton(onClick = { open(room.id, EventId(event), thread?.let(::ThreadId)) }) {
                                Text(stringResource(R.string.work_chat))
                            }
                        }
                    }
                }
            }
        }
    }
}

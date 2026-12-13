// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import android.animation.ValueAnimator
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.messages.impl.R
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.Locale

@StringRes
private fun WorkKind.label(active: Boolean): Int = when (this) {
    WorkKind.QUEUE -> if (active) R.string.nova_progress_now_queue else R.string.nova_progress_name_queue
    WorkKind.WORK -> if (active) R.string.nova_progress_now_work else R.string.nova_progress_name_work
    WorkKind.TOOL -> if (active) R.string.nova_progress_now_tool else R.string.nova_progress_name_tool
    WorkKind.SEARCH -> if (active) R.string.nova_progress_now_search else R.string.nova_progress_name_search
    WorkKind.OPEN -> if (active) R.string.nova_progress_now_open else R.string.nova_progress_name_open
    WorkKind.COMPARE -> if (active) R.string.nova_progress_now_compare else R.string.nova_progress_name_compare
    WorkKind.CODE -> if (active) R.string.nova_progress_now_code else R.string.nova_progress_name_code
    WorkKind.TEST -> if (active) R.string.nova_progress_now_test else R.string.nova_progress_name_test
    WorkKind.MODEL -> if (active) R.string.nova_progress_now_model else R.string.nova_progress_name_model
    WorkKind.RETRY -> if (active) R.string.nova_progress_now_retry else R.string.nova_progress_name_retry
    WorkKind.APPROVAL -> if (active) R.string.nova_progress_now_approval else R.string.nova_progress_name_approval
    WorkKind.QUESTION -> if (active) R.string.nova_progress_now_question else R.string.nova_progress_name_question
    WorkKind.STT -> if (active) R.string.nova_progress_now_stt else R.string.nova_progress_name_stt
    WorkKind.TTS -> if (active) R.string.nova_progress_now_tts else R.string.nova_progress_name_tts
    WorkKind.RENDER -> if (active) R.string.nova_progress_now_render else R.string.nova_progress_name_render
    WorkKind.DELIVERY -> if (active) R.string.nova_progress_now_delivery else R.string.nova_progress_name_delivery
}

@StringRes
private fun WorkState.label(): Int = when (this) {
    WorkState.RUNNING -> R.string.nova_progress_running
    WorkState.WAITING -> R.string.nova_progress_waiting
    WorkState.SEALED -> R.string.nova_progress_sealed
    WorkState.COMPLETED -> R.string.nova_progress_completed
    WorkState.FAILED -> R.string.nova_progress_failed
    WorkState.CANCELLED -> R.string.nova_progress_cancelled
    WorkState.REJECTED -> R.string.nova_progress_rejected
    WorkState.STALE -> R.string.nova_progress_stale
    WorkState.UNKNOWN -> R.string.nova_progress_unknown
    WorkState.BLOCKED -> R.string.nova_progress_blocked
}

@StringRes
private fun WorkError.label(): Int = when (this) {
    WorkError.TIMEOUT -> R.string.nova_progress_param_timeout
    WorkError.DENIED -> R.string.nova_progress_param_denied
    WorkError.UNAVAILABLE -> R.string.nova_progress_param_unavailable
    WorkError.INVALID_INPUT -> R.string.nova_progress_param_invalid_input
    WorkError.FAILED -> R.string.nova_progress_param_unspecified
}

private fun String.displayName() = replace('_', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) }

@Composable
private fun WorkStep.title(active: Boolean = false): String {
    val translated = if (LocalConfiguration.current.locales[0].language == "de") actionDe else null
    return translated ?: action ?: tool?.displayName() ?: stringResource(kind.label(active))
}

@Composable
private fun JsonPrimitive.parameterValue(): String = when (booleanOrNull) {
    true -> stringResource(R.string.nova_progress_param_yes)
    false -> stringResource(R.string.nova_progress_param_no)
    null -> content.replace('.', java.text.DecimalFormatSymbols.getInstance(LocalConfiguration.current.locales[0]).decimalSeparator)
}

@Composable
internal fun ProgressPhase.headline(): String {
    if (state == WorkState.RUNNING || state == WorkState.SEALED || state == WorkState.COMPLETED) {
        title?.let { label ->
            return if (parallel > 1 && active) stringResource(R.string.nova_progress_parallel, label, parallel) else label
        }
    }
    if (state == WorkState.RUNNING || state == WorkState.WAITING) {
        val active = parallel
        val step = current
        val title = when {
            step == null -> stringResource(state.label())
            state == WorkState.WAITING && step.kind !in waitingKinds -> stringResource(state.label())
            else -> step.title(active = true)
        }
        return if (active > 1) stringResource(R.string.nova_progress_parallel, title, active) else title
    }
    if (steps.isEmpty() || (state != WorkState.SEALED && state != WorkState.COMPLETED)) return stringResource(state.label())
    val work = steps.filter { it.operation }.ifEmpty { steps.filterNot { it.kind in waitingKinds || it.kind == WorkKind.DELIVERY }.ifEmpty { steps } }
    val label = when {
        work.all { it.kind in research } -> R.string.nova_progress_research
        work.all { it.kind in media } -> R.string.nova_progress_media
        work.any { it.kind == WorkKind.TEST } -> R.string.nova_progress_name_test
        else -> R.string.nova_progress_name_work
    }
    return work.singleOrNull()?.title() ?: stringResource(R.string.nova_progress_steps, stringResource(label), work.size)
}

private val waitingKinds = setOf(WorkKind.APPROVAL, WorkKind.QUESTION, WorkKind.MODEL, WorkKind.QUEUE, WorkKind.RETRY)
private val research = setOf(WorkKind.OPEN, WorkKind.SEARCH, WorkKind.COMPARE)
private val media = setOf(WorkKind.STT, WorkKind.TTS, WorkKind.RENDER, WorkKind.DELIVERY)

@Composable
private fun StateIcon(state: WorkState, detail: Boolean = false) {
    val modifier = Modifier.size(if (detail) 16.dp else 18.dp).clearAndSetSemantics {}
    val colors = ElementTheme.colors
    when (state) {
        WorkState.RUNNING -> if (ValueAnimator.areAnimatorsEnabled()) {
            CircularProgressIndicator(modifier, colors.textActionAccent, strokeWidth = 2.dp)
        } else {
            Icon(CompoundIcons.Time(), null, modifier, colors.textActionAccent)
        }
        WorkState.UNKNOWN, WorkState.STALE -> Icon(CompoundIcons.Time(), null, modifier, colors.textSecondary)
        WorkState.WAITING -> Icon(CompoundIcons.Time(), null, modifier, colors.textActionAccent)
        WorkState.BLOCKED, WorkState.FAILED, WorkState.REJECTED -> Icon(CompoundIcons.ErrorSolid(), null, modifier, colors.textCriticalPrimary)
        WorkState.CANCELLED -> Icon(CompoundIcons.Close(), null, modifier, colors.textSecondary)
        else -> if (detail) Icon(CompoundIcons.Check(), null, modifier, colors.textActionAccent)
        else Icon(CompoundIcons.CheckCircle(), null, modifier, colors.textSecondary)
    }
}

@Composable
private fun DurationText(ms: Long, observedAt: Long? = null) {
    val elapsed by produceState(ms, ms, observedAt) {
        value = ms
        if (observedAt != null) {
            while (true) {
                value = ms + (SystemClock.elapsedRealtime() - observedAt).coerceAtLeast(0L)
                delay(1_000 - value % 1_000)
            }
        }
    }
    Text(
        if (elapsed < 1000) stringResource(R.string.nova_progress_brief) else stringResource(R.string.nova_progress_sec, elapsed / 1000),
        color = ElementTheme.colors.textSecondary,
        style = ElementTheme.typography.fontBodySmRegular,
        modifier = if (observedAt == null) Modifier else Modifier.clearAndSetSemantics {},
    )
}

@Composable
internal fun ActivityRow(
    phase: ProgressPhase,
    expanded: Boolean,
    feedback: StopFeedback? = null,
    toggle: () -> Unit,
) {
    var selected by remember(phase.id) { mutableStateOf<String?>(null) }
    var limit by remember(phase.id) { mutableIntStateOf(8) }
    val message = when (feedback) {
        StopFeedback.PENDING -> R.string.nova_progress_stopping
        StopFeedback.DENIED -> R.string.nova_progress_denied
        StopFeedback.UNCONFIRMED -> R.string.nova_progress_uncertain
        null -> null
    }
    val colors = ElementTheme.colors
    val fonts = ElementTheme.typography
    val largeText = LocalDensity.current.fontScale >= 1.5f
    val status = stringResource(phase.state.label())
    val action = stringResource(if (expanded) R.string.nova_progress_collapse else R.string.nova_progress_expand)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(onClickLabel = action, role = Role.Button, onClick = toggle)
                .semantics(mergeDescendants = true) {
                    stateDescription = status
                    if (feedback != null || phase.state == WorkState.WAITING || phase.state == WorkState.FAILED || phase.state == WorkState.STALE) {
                        liveRegion = LiveRegionMode.Polite
                    }
                }
                .padding(vertical = 8.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StateIcon(phase.state)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    message?.let { stringResource(it) } ?: phase.headline(),
                    color = if (expanded || phase.state == WorkState.WAITING) colors.textPrimary else colors.textSecondary,
                    style = if (expanded || phase.state == WorkState.WAITING) fonts.fontBodyMdMedium else fonts.fontBodyMdRegular,
                )
                if (!expanded && message == null && phase.state == WorkState.RUNNING && phase.title != null) {
                    phase.current?.let { step ->
                        val label = step.title(active = true)
                        if (label != phase.title) {
                            Text(label, color = colors.textSecondary, style = fonts.fontBodySmRegular)
                        }
                    }
                }
            }
            phase.durationMs?.let { DurationText(it, phase.observedAt) }
            Icon(if (expanded) CompoundIcons.ChevronUp() else CompoundIcons.ChevronDown(), null, Modifier.size(20.dp), colors.iconPrimary)
        }
        if (expanded) {
            if (phase.steps.isEmpty()) Text(stringResource(R.string.nova_progress_empty), color = colors.textSecondary, style = fonts.fontBodyMdRegular)
            if (phase.omitted > 0) {
                Text(stringResource(R.string.nova_progress_omitted, phase.omitted), color = colors.textSecondary, style = fonts.fontBodySmRegular)
            }
            val hidden = (phase.steps.size - limit).coerceAtLeast(0)
            if (hidden > 0) {
                TextButton(onClick = { limit += 16 }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.nova_progress_more, hidden), color = colors.textActionAccent)
                }
            }
            val details = stringResource(R.string.nova_progress_details)
            for ((index, step) in phase.steps.withIndex()) {
                if (index < hidden) continue
                key(step.id) {
                    val frozen = !step.state.terminal && (phase.state.terminal || phase.state == WorkState.STALE)
                    val border = colors.borderDisabled
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable(onClickLabel = details, role = Role.Button) { selected = step.id }
                            .semantics(mergeDescendants = true) {}
                            .drawBehind {
                                val inset = 13.dp.toPx()
                                val x = if (layoutDirection == LayoutDirection.Ltr) inset else size.width - inset
                                val gap = 12.dp.toPx()
                                if (index > hidden) drawLine(border, Offset(x, 0f), Offset(x, center.y - gap), 1.dp.toPx())
                                if (index < phase.steps.lastIndex) drawLine(border, Offset(x, center.y + gap), Offset(x, size.height), 1.dp.toPx())
                            }
                            .padding(horizontal = 5.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StateIcon(if (frozen) WorkState.STALE else step.state, detail = true)
                        Column(Modifier.weight(1f)) {
                            Text(
                                step.title(),
                                color = colors.textPrimary, style = fonts.fontBodyMdMedium,
                            )
                            val caption = when {
                                !frozen -> step.state.label()
                                phase.state == WorkState.SEALED -> R.string.nova_progress_continued
                                else -> R.string.nova_progress_last
                            }
                            val detail = step.exitCode?.let { stringResource(R.string.nova_progress_exit, stringResource(caption), it) }
                            val context = listOfNotNull(
                                step.tool?.takeIf { step.action != null || step.actionDe != null },
                                detail ?: stringResource(caption),
                            ).joinToString(" · ")
                            Text(context, color = colors.textSecondary, style = fonts.fontBodySmRegular)
                            if (largeText) StepDuration(phase, step)
                        }
                        if (!largeText) StepDuration(phase, step)
                        Icon(CompoundIcons.ChevronRight(), null, Modifier.size(16.dp), colors.textSecondary)
                    }
                }
            }
        }
        phase.steps.firstOrNull { it.id == selected }?.let { step ->
            StepDetails(phase, step) { selected = null }
        }
    }
}

// Phase time is wall time. Individual steps may overlap and must never be added together.
@Composable
private fun StepDuration(phase: ProgressPhase, step: WorkStep) {
    val ms = step.durationMs ?: return
    when {
        step.state.terminal -> DurationText(ms)
        step.state == WorkState.RUNNING && phase.active -> DurationText(ms, phase.observedAt)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StepDetails(phase: ProgressPhase, step: WorkStep, close: () -> Unit) {
    val colors = ElementTheme.colors
    val fonts = ElementTheme.typography
    val frozen = !step.state.terminal && !phase.active
    val caption = when {
        !frozen -> step.state.label()
        phase.state == WorkState.SEALED -> R.string.nova_progress_continued
        else -> R.string.nova_progress_last
    }
    ModalBottomSheet(
        onDismissRequest = close,
        containerColor = colors.bgCanvasDefault,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 22.dp, end = 22.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    step.title(), Modifier.weight(1f),
                    color = colors.textPrimary, style = fonts.fontHeadingMdBold,
                )
                IconButton(onClick = close, modifier = Modifier.size(48.dp)) {
                    Icon(CompoundIcons.Close(), stringResource(R.string.nova_progress_close), tint = colors.iconPrimary)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StateIcon(if (frozen) WorkState.STALE else step.state, detail = true)
                Text(stringResource(caption), Modifier.weight(1f), color = colors.textPrimary, style = fonts.fontBodyMdMedium)
                StepDuration(phase, step)
            }
            HorizontalDivider(color = colors.borderDisabled)
            phase.title?.takeUnless { it == step.action || it == step.actionDe }?.let {
                DetailPair(R.string.nova_record_goal, it)
            }
            step.error?.let { DetailPair(R.string.nova_progress_param_reason, stringResource(it.label())) }
            step.tool?.let { DetailPair(R.string.nova_progress_tool, it) }
            for ((name, value) in step.parameters) {
                val field = step.labels[name]
                val label = if (LocalConfiguration.current.locales[0].language == "de") field?.de else field?.en
                DetailPair(label ?: name.displayName(), value.parameterValue() + field?.unit?.let { " $it" }.orEmpty())
            }
            DetailPair(R.string.nova_progress_order, stringResource(R.string.nova_progress_position, phase.steps.indexOf(step) + 1, phase.steps.size))
            step.exitCode?.let { DetailPair(R.string.nova_progress_code, it.toString()) }
            if (step.hasDetails) {
                val chat = LocalChatActivity.current
                // One fresh read when an open, running step finishes. Never poll or fetch on chat open.
                if (chat != null) key(chat, phase.id, step.id, step.state.terminal) {
                    RecordView(chat, phase.id, step.id)
                }
            }
            if (step.redacted && !step.hasDetails) {
                Text(stringResource(R.string.nova_progress_safe), color = colors.textSecondary, style = fonts.fontBodySmRegular)
            }
        }
    }
}

@Composable
private fun RecordView(chat: ChatActivity, phase: PhaseId, step: String) {
    val owner = LocalLifecycleOwner.current
    var pages by remember { mutableStateOf<List<RecordPage>>(emptyList()) }
    var offset by remember { mutableIntStateOf(0) }
    var generation by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(owner, generation) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            loading = true
            val page = chat.details(phase, step, offset) ?: RecordPage(Availability.UNAVAILABLE)
            pages = if (offset == 0 || page.status != Availability.OK) listOf(page) else pages + page
            loading = false
        }
    }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                awaitCancellation()
            } finally {
                pages = emptyList()
                offset = 0
            }
        }
    }
    HorizontalDivider(color = ElementTheme.colors.borderDisabled)
    Text(stringResource(R.string.nova_record_heading), style = ElementTheme.typography.fontBodyMdMedium)
    for (page in pages) {
        val message = when (page.status) {
            Availability.EXPIRED -> R.string.nova_record_expired
            Availability.DENIED -> R.string.nova_record_denied
            Availability.UNAVAILABLE -> R.string.nova_record_unavailable
            Availability.OK -> if (page.entries.isEmpty()) R.string.nova_record_unavailable else null
        }
        message?.let { Text(stringResource(it)) }
        for (line in page.entries) EvidenceLine(line)
        if (page.truncated) Text(stringResource(R.string.nova_record_incomplete))
    }
    val next = pages.lastOrNull()?.next
    if (loading) {
        Text(stringResource(R.string.nova_record_loading), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    } else {
        TextButton(
            onClick = {
                offset = next ?: 0
                loading = true
                generation++
            },
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(stringResource(if (next == null) R.string.nova_record_refresh else R.string.nova_record_more))
        }
    }
}

@Composable
private fun EvidenceLine(line: RecordLine) {
    val label = when (line.kind) {
        Evidence.REQUESTED -> R.string.nova_record_requested
        Evidence.EFFECTIVE -> R.string.nova_record_effective
        Evidence.STARTED -> R.string.nova_record_started
        Evidence.RESULT -> R.string.nova_record_result
        Evidence.OUTPUT -> R.string.nova_record_output
        Evidence.FINISHED -> R.string.nova_record_finished
        Evidence.WARNING -> R.string.nova_record_warning
    }
    val locale = LocalConfiguration.current.locales[0]
    val time = remember(line, locale) {
        java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM, locale).format(java.util.Date(line.time))
    }
    val colors = ElementTheme.colors
    val fonts = ElementTheme.typography
    val warning = line.kind == Evidence.WARNING
    val announce = if (warning) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
    Column(
        Modifier.fillMaxWidth().background(colors.bgSubtlePrimary, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = announce.semantics(mergeDescendants = true) {}) {
            Text(
                stringResource(label), Modifier.weight(1f),
                color = if (warning) colors.textCriticalPrimary else colors.textPrimary,
                style = fonts.fontBodySmMedium,
            )
            Text(time, color = colors.textSecondary, style = fonts.fontBodySmRegular)
        }
        if (line.fullyMasked) {
            Text(stringResource(R.string.nova_record_hidden), color = colors.textSecondary, style = fonts.fontBodySmRegular)
        } else {
            SelectionContainer {
                Text(
                    line.text,
                    Modifier.fillMaxWidth(),
                    fontFamily = FontFamily.Monospace,
                    color = colors.textPrimary,
                    style = fonts.fontBodySmRegular.copy(textDirection = TextDirection.Ltr),
                )
            }
            if (line.masked) Text(stringResource(R.string.nova_record_masked), color = colors.textSecondary, style = fonts.fontBodySmRegular)
        }
    }
}

@Composable
private fun DetailPair(@StringRes label: Int, value: String) = DetailPair(stringResource(label), value)

@Composable
private fun DetailPair(label: String, value: String) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, Modifier.weight(1f), color = ElementTheme.colors.textSecondary, style = ElementTheme.typography.fontBodySmRegular)
        Text(value, Modifier.weight(1f, fill = false), color = ElementTheme.colors.textPrimary, style = ElementTheme.typography.fontBodySmMedium)
    }
}

@PreviewsDayNight
@Composable
internal fun ActivityRowPreview() = ElementPreview {
    Column {
        val task = ProgressPhase(
            PhaseId("request", "turn", 1), null, 2, WorkState.RUNNING,
            listOf(WorkStep("s1", WorkKind.SEARCH, WorkState.COMPLETED, 4000), WorkStep("s2", WorkKind.OPEN, WorkState.RUNNING, null)), 7000,
        )
        ActivityRow(task, true) {}
        ActivityRow(task.copy(state = WorkState.SEALED), false) {}
        ActivityRow(task.copy(state = WorkState.WAITING, steps = listOf(WorkStep("s3", WorkKind.APPROVAL, WorkState.WAITING, null))), false) {}
        ActivityRow(task.copy(state = WorkState.STALE), false) {}
        ActivityRow(task.copy(state = WorkState.FAILED), false) {}
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.messages.impl.R
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import kotlinx.coroutines.delay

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
}

@Composable
private fun ProgressPhase.headline(): String {
    if (state == WorkState.RUNNING || state == WorkState.WAITING) {
        val active = steps.count { !it.state.terminal }
        val kind = current?.kind
        val title = when {
            kind == null -> stringResource(state.label())
            state == WorkState.WAITING && kind !in waitingKinds -> stringResource(state.label())
            else -> stringResource(kind.label(true))
        }
        return if (active > 1) stringResource(R.string.nova_progress_parallel, title, active) else title
    }
    if (steps.isEmpty() || (state != WorkState.SEALED && state != WorkState.COMPLETED)) return stringResource(state.label())
    val label = when {
        steps.size == 1 -> steps.first().kind.label(false)
        steps.all { it.kind in research } -> R.string.nova_progress_research
        steps.all { it.kind in media } -> R.string.nova_progress_media
        steps.any { it.kind == WorkKind.TEST } -> R.string.nova_progress_name_test
        else -> R.string.nova_progress_name_work
    }
    val title = stringResource(label)
    return if (steps.size == 1) title else stringResource(R.string.nova_progress_steps, title, steps.size)
}

private val waitingKinds = setOf(WorkKind.APPROVAL, WorkKind.QUESTION, WorkKind.MODEL, WorkKind.QUEUE, WorkKind.RETRY)
private val research = setOf(WorkKind.OPEN, WorkKind.SEARCH, WorkKind.COMPARE)
private val media = setOf(WorkKind.STT, WorkKind.TTS, WorkKind.RENDER, WorkKind.DELIVERY)

@Composable
private fun StateIcon(state: WorkState, detail: Boolean = false) {
    val modifier = Modifier.size(if (detail) 16.dp else 18.dp).clearAndSetSemantics {}
    val colors = ElementTheme.colors
    when (state) {
        WorkState.RUNNING -> CircularProgressIndicator(modifier, colors.textActionAccent, strokeWidth = 2.dp)
        WorkState.STALE -> Icon(CompoundIcons.Time(), null, modifier, colors.textSecondary)
        WorkState.WAITING -> Icon(CompoundIcons.Time(), null, modifier, colors.textActionAccent)
        WorkState.FAILED, WorkState.REJECTED -> Icon(CompoundIcons.ErrorSolid(), null, modifier, colors.textCriticalPrimary)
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
internal fun ActivityRow(phase: ProgressPhase, expanded: Boolean, toggle: () -> Unit) {
    val colors = ElementTheme.colors
    val fonts = ElementTheme.typography
    val status = stringResource(phase.state.label())
    val action = stringResource(if (expanded) R.string.nova_progress_collapse else R.string.nova_progress_expand)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(onClickLabel = action, role = Role.Button, onClick = toggle)
                .semantics(mergeDescendants = true) {
                    stateDescription = status
                    if (phase.state == WorkState.WAITING || phase.state == WorkState.FAILED || phase.state == WorkState.STALE) {
                        liveRegion = LiveRegionMode.Polite
                    }
                }
                .padding(vertical = 8.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StateIcon(phase.state)
            Text(
                phase.headline(),
                Modifier.weight(1f),
                color = if (expanded || phase.state == WorkState.WAITING) colors.textPrimary else colors.textSecondary,
                style = if (expanded || phase.state == WorkState.WAITING) fonts.fontBodyMdMedium else fonts.fontBodyMdRegular,
            )
            phase.durationMs?.let { DurationText(it, phase.observedAt) }
            Icon(if (expanded) CompoundIcons.ChevronUp() else CompoundIcons.ChevronDown(), null, Modifier.size(20.dp), colors.iconPrimary)
        }
        if (expanded) {
            if (phase.steps.isEmpty()) Text(stringResource(R.string.nova_progress_empty), color = colors.textSecondary, style = fonts.fontBodyMdRegular)
            for ((index, step) in phase.steps.withIndex()) {
                val frozen = !step.state.terminal && (phase.state.terminal || phase.state == WorkState.STALE)
                val border = colors.borderDisabled
                Row(
                    Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}
                        .drawBehind {
                            val inset = 13.dp.toPx()
                            val x = if (layoutDirection == LayoutDirection.Ltr) inset else size.width - inset
                            val gap = 12.dp.toPx()
                            if (index > 0) drawLine(border, Offset(x, 0f), Offset(x, center.y - gap), 1.dp.toPx())
                            if (index < phase.steps.lastIndex) drawLine(border, Offset(x, center.y + gap), Offset(x, size.height), 1.dp.toPx())
                        }
                        .padding(horizontal = 5.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StateIcon(if (frozen) WorkState.STALE else step.state, detail = true)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(step.kind.label(false)), color = colors.textPrimary, style = fonts.fontBodyMdMedium)
                        val caption = when {
                            !frozen -> step.state.label()
                            phase.state == WorkState.SEALED -> R.string.nova_progress_continued
                            else -> R.string.nova_progress_last
                        }
                        val detail = step.exitCode?.let { stringResource(R.string.nova_progress_exit, stringResource(caption), it) }
                        Text(detail ?: stringResource(caption), color = colors.textSecondary, style = fonts.fontBodySmRegular)
                    }
                    step.durationMs?.let { DurationText(it) }
                }
            }
        }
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

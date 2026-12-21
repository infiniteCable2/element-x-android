/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.callnative.impl.AssistantVoiceCaption
import io.element.android.features.callnative.impl.TalkActivity
import io.element.android.features.callnative.impl.TalkInputOutcome
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.CircularProgressIndicator
import io.element.android.libraries.designsystem.theme.components.Icon
import io.element.android.libraries.designsystem.theme.components.IconButton
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.designsystem.theme.components.TextButton
import io.element.android.x.R

internal val assistantExpandedPanelCornerRadius = 28.dp
internal val assistantCompactPanelCornerRadius = 16.dp

@Composable
internal fun AssistantVoiceStatusCard(
    state: AssistantVoiceState,
    lockscreen: Boolean,
    transparency: Int,
    onOpenChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.widthIn(max = 400.dp).fillMaxWidth(),
        color = ElementTheme.colors.bgCanvasDefault.copy(alpha = 1f - transparency.coerceIn(0, 60) / 100f),
        shape = RoundedCornerShape(assistantExpandedPanelCornerRadius),
        shadowElevation = 6.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = state.assistantName?.takeUnless { lockscreen } ?: stringResource(R.string.screen_assistant_chat_title),
                style = ElementTheme.typography.fontBodyMdMedium,
            )
            Text(
                text = stringResource(state.phase.label()),
                color = ElementTheme.colors.textSecondary,
                style = ElementTheme.typography.fontBodySmRegular,
            )
            if (!lockscreen && state.phase == AssistantVoicePhase.OpenChat) {
                TextButton(text = stringResource(R.string.screen_assistant_chat_open), onClick = onOpenChat)
            }
        }
    }
}

@PreviewsDayNight
@Composable
private fun AssistantVoiceStatusCardPreview() = ElementPreview {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AssistantVoiceStatusCard(AssistantVoiceState(AssistantVoicePhase.Failed), lockscreen = false, transparency = 0, onOpenChat = {})
        AssistantVoiceStatusCard(AssistantVoiceState(AssistantVoicePhase.OpenChat), lockscreen = false, transparency = 0, onOpenChat = {})
    }
}

@Composable
internal fun AssistantVoiceBar(
    state: AssistantVoiceState,
    captions: List<AssistantVoiceCaption>,
    onMute: () -> Unit,
    onHangUp: () -> Unit,
    onHide: () -> Unit,
    transparency: Int = 0,
    compact: Boolean = false,
    onExpand: () -> Unit = {},
    lockscreen: Boolean = false,
    onMove: ((Dp) -> Boolean)? = null,
    maxTranscriptHeight: Dp = 520.dp,
    animateBand: Boolean = true,
    modifier: Modifier = Modifier,
    audioOutputEnabled: Boolean? = null,
    onToggleAudioOutput: (() -> Unit)? = null,
    spokenCaptionSequence: Long? = null,
    toolboxReadOnly: Boolean = false,
    transcriptOnly: Boolean = false,
    transcriptOpen: Boolean = true,
    onCloseTranscript: (() -> Unit)? = null,
) {
    val phase = state.phase
    val callActive = phase.isOngoing
    val talkStatus = state.talkStatus()
    val working = talkStatus?.signal == AssistantVoiceSignal.Work &&
        (talkStatus != AssistantTalkStatus.PreparingAudio || state.activity?.output?.purpose == TalkActivity.OutputPurpose.SPEECH)
    val speaking = talkStatus == AssistantTalkStatus.Speaking
    var lastIdleCaption by remember { mutableStateOf(0L) }
    var responseBoundary by remember { mutableStateOf(0L) }
    var workInProgress by remember { mutableStateOf(false) }
    val newWork = working && !workInProgress
    val latestCaption = captions.lastOrNull { !it.provisional }
    val lastUserCaption = captions.lastOrNull { !it.provisional && it.role == AssistantVoiceCaption.Role.User }?.sequence ?: 0L
    val responseStart = maxOf(lastUserCaption, if (newWork) lastIdleCaption else responseBoundary)
    val awaitingText = (working || speaking) && (latestCaption?.sequence ?: 0L) <= responseStart
    SideEffect {
        if (newWork) responseBoundary = lastIdleCaption
        workInProgress = working || speaking && workInProgress
        // A newer work phase can start before the next user caption arrives.
        if (!workInProgress && !speaking) lastIdleCaption = latestCaption?.sequence ?: 0L
    }
    val signal = talkStatus?.signal ?: phase.signal()
    val colour = animateColorAsState(signal.colour(), animationSpec = tween(320), label = "Assistant outline colour")
    val fade = if (animateBand && callActive && signal != AssistantVoiceSignal.Neutral) {
        rememberInfiniteTransition(label = "Assistant outline").animateFloat(
            initialValue = 0.68f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2_200), RepeatMode.Reverse),
            label = "Assistant outline fade",
        )
    } else {
        rememberUpdatedState(1f)
    }
    val radius = if (compact) assistantCompactPanelCornerRadius else assistantExpandedPanelCornerRadius
    val title = state.assistantName?.takeUnless { lockscreen } ?: stringResource(R.string.screen_assistant_chat_title)
    val scroll = rememberLazyListState()
    var following by remember(scroll) { mutableStateOf(true) }
    // Keep manual mode while the panel is collapsed and reopened.
    LaunchedEffect(scroll) {
        scroll.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) following = false
        }
    }
    val transcriptHeight = minOf(240.dp, maxTranscriptHeight)
    val hasTranscript = callActive && transcriptHeight > 0.dp && (captions.isNotEmpty() || state.inputOutcome != null || awaitingText)
    if (transcriptOnly && (!transcriptOpen || !hasTranscript)) return
    var dragging by remember { mutableStateOf(false) }
    val lift = animateFloatAsState(if (dragging) 1f else 0f, animationSpec = tween(160), label = "Assistant drag lift")
    Surface(
        modifier = modifier.fillMaxWidth().then(if (transcriptOnly) Modifier else Modifier.assistantOutline(colour, fade, lift, radius)),
        color = ElementTheme.colors.bgCanvasDefault.copy(alpha = 1f - transparency.coerceIn(0, 60) / 100f),
        shape = RoundedCornerShape(radius),
        shadowElevation = (if (compact) 6.dp else 12.dp) + 16.dp * lift.value,
    ) {
        Column {
            if (!transcriptOnly) AssistantVoiceHeader(
                state = state,
                title = title,
                statusLabel = state.displayLabel(talkStatus),
                colour = colour.value,
                lift = lift.value,
                compact = compact,
                onMute = onMute,
                onHangUp = onHangUp,
                onTogglePanel = if (compact) onExpand else onHide,
                onMove = onMove,
                onDragState = { dragging = it },
                audioOutputEnabled = audioOutputEnabled,
                onToggleAudioOutput = onToggleAudioOutput,
            )
            if (toolboxReadOnly && callActive) {
                Text(
                    text = stringResource(R.string.screen_assistant_toolbox_read_only_call),
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
                    color = ElementTheme.colors.textSecondary,
                    style = ElementTheme.typography.fontBodySmRegular,
                )
            }
            if (!compact && !lockscreen && hasTranscript) {
                if (onCloseTranscript != null) {
                    IconButton(onClick = onCloseTranscript, modifier = Modifier.align(Alignment.End)) {
                        Icon(CompoundIcons.Close(), stringResource(R.string.screen_assistant_dot_hide_text))
                    }
                }
                AssistantTranscript(
                    captions, transcriptHeight, scroll, title, state.inputOutcome, awaitingText,
                    spokenCaptionSequence?.takeIf { it > responseStart },
                    automaticScroll = audioOutputEnabled != false,
                    following = following,
                )
                if (!following && audioOutputEnabled != false) {
                    TextButton(
                        text = stringResource(R.string.screen_assistant_voice_resume_following),
                        onClick = { following = true },
                        modifier = Modifier.align(Alignment.End).padding(horizontal = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AssistantVoiceHeader(
    state: AssistantVoiceState,
    title: String,
    statusLabel: Int,
    colour: Color,
    lift: Float,
    compact: Boolean,
    onMute: () -> Unit,
    onHangUp: () -> Unit,
    onTogglePanel: () -> Unit,
    onMove: ((Dp) -> Boolean)?,
    onDragState: (Boolean) -> Unit,
    audioOutputEnabled: Boolean?,
    onToggleAudioOutput: (() -> Unit)?,
) {
    val callActive = state.phase.isOngoing
    Row(
        modifier = Modifier.fillMaxWidth().height(48.dp).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).fillMaxHeight()
                .background(colour.copy(alpha = 0.24f * lift), RoundedCornerShape(10.dp))
                .assistantMoveArea(onMove, onDragState),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.showActivity) {
                AssistantActivityIndicator(Modifier.size(20.dp), colour)
            } else if (callActive) {
                VoiceLevel(state.level, colour)
            }
            Column(Modifier.weight(1f).padding(start = if (callActive) 8.dp else 0.dp)) {
                Text(
                    text = title,
                    style = ElementTheme.typography.fontBodySmMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(statusLabel),
                    color = ElementTheme.colors.textSecondary,
                    style = ElementTheme.typography.fontBodyXsMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (callActive) {
            AssistantMicrophoneButton(state, onMute)
            AssistantAudioOutputButton(audioOutputEnabled, onToggleAudioOutput)
            IconButton(onClick = onHangUp) {
                Icon(
                    CompoundIcons.EndCall(),
                    stringResource(R.string.screen_assistant_voice_hang_up),
                    tint = ElementTheme.colors.iconCriticalPrimary,
                )
            }
        }
        IconButton(onClick = onTogglePanel, enabled = !compact || callActive) {
            Icon(
                if (compact) CompoundIcons.ChevronUp() else CompoundIcons.ChevronDown(),
                stringResource(if (compact) R.string.screen_assistant_voice_expand else R.string.screen_assistant_voice_hide),
            )
        }
    }
}

@Composable
internal fun AssistantMicrophoneButton(state: AssistantVoiceState, onMute: () -> Unit) {
    val label = stringResource(if (state.muted) R.string.screen_assistant_voice_unmute else R.string.screen_assistant_voice_mute)
    val enabled = state.phase == AssistantVoicePhase.Connected || state.phase == AssistantVoicePhase.Muted
    IconButton(onClick = onMute, enabled = enabled) {
        Icon(if (state.muted) CompoundIcons.MicOff() else CompoundIcons.MicOn(), label)
    }
}

@Composable
internal fun AssistantAudioOutputButton(outputEnabled: Boolean?, onToggle: (() -> Unit)?) {
    val label = stringResource(when (outputEnabled) {
        null -> R.string.screen_assistant_voice_audio_unavailable
        true -> R.string.screen_assistant_voice_disable_audio
        false -> R.string.screen_assistant_voice_enable_audio
    })
    IconButton(onClick = { onToggle?.invoke() }, enabled = outputEnabled != null && onToggle != null) {
        Icon(if (outputEnabled == false) CompoundIcons.VolumeOff() else CompoundIcons.VolumeOn(), label)
    }
}

@Composable
private fun Modifier.assistantMoveArea(onMove: ((Dp) -> Boolean)?, onDragState: (Boolean) -> Unit): Modifier {
    if (onMove == null) return this
    val move by rememberUpdatedState(onMove)
    val dragState by rememberUpdatedState(onDragState)
    val label = stringResource(R.string.a11y_assistant_move)
    val up = stringResource(R.string.a11y_assistant_move_up)
    val down = stringResource(R.string.a11y_assistant_move_down)
    return pointerInput(Unit) {
        detectDragGesturesAfterLongPress(
            onDragStart = { dragState(true) },
            onDragEnd = { dragState(false) },
            onDragCancel = { dragState(false) },
        ) { change, delta ->
            change.consume()
            move(-delta.y.toDp())
        }
    }.semantics {
        contentDescription = label
        customActions = listOf(
            CustomAccessibilityAction(up) { move(56.dp) },
            CustomAccessibilityAction(down) { move(-56.dp) },
        )
    }
}

@Composable
private fun AssistantInputOutcome(outcome: TalkInputOutcome) {
    val label = when (outcome.outcome) {
        TalkInputOutcome.Outcome.NO_INPUT -> R.string.screen_assistant_outcome_no_input
        TalkInputOutcome.Outcome.REJECTED -> R.string.screen_assistant_outcome_rejected
        TalkInputOutcome.Outcome.FAILED -> R.string.screen_assistant_outcome_failed
        else -> return
    }
    Text(
        text = stringResource(label),
        style = ElementTheme.typography.fontBodySmRegular,
        color = ElementTheme.colors.textSecondary,
        modifier = Modifier.padding(vertical = 4.dp),
    )
}

@Composable
private fun AssistantTranscript(
    captions: List<AssistantVoiceCaption>,
    maxHeight: Dp,
    scroll: LazyListState,
    assistantName: String,
    outcome: TalkInputOutcome?,
    awaitingText: Boolean,
    spokenSequence: Long?,
    automaticScroll: Boolean,
    following: Boolean,
) {
    // A matching audio cue follows that sentence. Otherwise follow newly available text, never a guessed playback time.
    val spokenIndex = captions.indexOfFirst { it.sequence == spokenSequence }
    val target = when {
        captions.lastOrNull()?.provisional == true -> captions.lastIndex
        awaitingText -> captions.size + if (outcome != null) 1 else 0
        spokenIndex >= 0 && captions.lastOrNull()?.role == AssistantVoiceCaption.Role.Assistant -> spokenIndex
        else -> captions.lastIndex
    }
    LaunchedEffect(scroll, automaticScroll, following, target, captions.getOrNull(target)) {
        if (automaticScroll && following && target >= 0) scroll.scrollToItem(target)
    }
    LazyColumn(
        state = scroll,
        modifier = Modifier.fillMaxWidth().heightIn(max = maxHeight),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(captions, key = { _, caption -> caption.sequence }) { index, caption ->
            val fromUser = caption.role == AssistantVoiceCaption.Role.User
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (captions.getOrNull(index - 1)?.role != caption.role) {
                    Text(
                        text = if (fromUser) stringResource(R.string.screen_assistant_voice_you) else assistantName,
                        color = ElementTheme.colors.textSecondary,
                        style = ElementTheme.typography.fontBodySmMedium,
                    )
                }
                Text(
                    text = caption.text,
                    fontStyle = if (caption.provisional) FontStyle.Italic else null,
                    color = if (fromUser) ElementTheme.colors.textSecondary else ElementTheme.colors.textPrimary,
                    style = ElementTheme.typography.fontBodyMdRegular,
                )
            }
        }
        if (outcome != null) item { AssistantInputOutcome(outcome) }
        if (awaitingText) {
            item(key = "awaiting-text") {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.screen_assistant_response_preparing),
                        color = ElementTheme.colors.textSecondary,
                        style = ElementTheme.typography.fontBodySmRegular,
                    )
                }
            }
        }
    }
}

@Composable
internal fun AssistantActivityIndicator(modifier: Modifier, colour: Color) {
    CircularProgressIndicator(
        modifier = modifier.clearAndSetSemantics {},
        color = colour,
        strokeWidth = 2.dp,
    )
}

@Composable
private fun VoiceLevel(inputLevel: Float, signalColour: Color) {
    val level by animateFloatAsState(inputLevel, label = "Voice level")
    val colour = lerp(ElementTheme.colors.textSecondary, signalColour, 0.50f)
    Canvas(Modifier.size(20.dp)) {
        for (index in 0..4) {
            val factor = 1f - 0.3f * kotlin.math.abs(2 - index)
            val x = size.width * (index + 0.5f) / 5f
            val halfHeight = size.height * factor * (0.13f + level * 0.33f)
            drawLine(
                color = colour,
                start = Offset(x, center.y - halfHeight),
                end = Offset(x, center.y + halfHeight),
                strokeWidth = 1.5.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

private fun Modifier.assistantOutline(colour: State<Color>, fade: State<Float>, lift: State<Float>, radius: Dp): Modifier = drawWithCache {
    val stroke = Stroke(width = (1.5f + 1.5f * lift.value).dp.toPx())
    val inset = stroke.width / 2f
    val outlineSize = Size((size.width - stroke.width).coerceAtLeast(0f), (size.height - stroke.width).coerceAtLeast(0f))
    val corner = CornerRadius((radius.toPx() - inset).coerceAtLeast(0f))
    val tint = colour.value
    val brush = Brush.horizontalGradient(
        0f to tint.copy(alpha = 0.65f),
        0.24f to tint,
        0.76f to tint,
        1f to tint.copy(alpha = 0.65f),
        endX = size.width,
    )
    onDrawWithContent {
        drawContent()
        val opacity = fade.value + (1f - fade.value) * lift.value
        drawRoundRect(brush, topLeft = Offset(inset, inset), size = outlineSize, cornerRadius = corner, alpha = opacity, style = stroke)
    }
}

@Composable
internal fun AssistantVoiceSignal.colour(): Color = when (this) {
    AssistantVoiceSignal.Connecting -> Color(0xFFE7AD29)
    AssistantVoiceSignal.Ready -> Color(0xFF37B879)
    AssistantVoiceSignal.Input -> Color(0xFF529DFF)
    AssistantVoiceSignal.Work -> Color(0xFF9275E8)
    AssistantVoiceSignal.Output -> if (ElementTheme.isLightTheme) Color(0xFF8E9FB4) else Color(0xFFE8F1FF)
    AssistantVoiceSignal.Ended -> Color(0xFFEB576B)
    AssistantVoiceSignal.Neutral -> ElementTheme.colors.textSecondary
}

internal fun AssistantVoicePhase.label() = when (this) {
    AssistantVoicePhase.Connecting -> R.string.screen_assistant_voice_connecting
    AssistantVoicePhase.Connected -> R.string.screen_assistant_voice_connected
    AssistantVoicePhase.Muted -> R.string.screen_assistant_voice_muted
    AssistantVoicePhase.Ended -> R.string.screen_assistant_voice_ended
    AssistantVoicePhase.NoSpeech -> R.string.screen_assistant_voice_no_speech
    AssistantVoicePhase.OpenChat -> R.string.screen_assistant_chat_ready
    AssistantVoicePhase.NotConfigured -> R.string.screen_assistant_chat_not_configured
    AssistantVoicePhase.Locked -> R.string.screen_assistant_chat_locked
    AssistantVoicePhase.Permission -> R.string.screen_assistant_voice_permission
    AssistantVoicePhase.DirectChatRequired -> R.string.screen_assistant_voice_direct
    AssistantVoicePhase.Busy -> R.string.screen_assistant_voice_busy
    AssistantVoicePhase.Failed -> R.string.screen_assistant_voice_failed
}

internal class AssistantVoicePreviewStates : PreviewParameterProvider<AssistantVoiceState> {
    override val values = AssistantVoicePhase.entries.asSequence().map { phase ->
        AssistantVoiceState(phase, muted = phase == AssistantVoicePhase.Muted, level = 0.65f)
    }
}

@PreviewsDayNight
@Composable
private fun AssistantVoicePreview(@PreviewParameter(AssistantVoicePreviewStates::class) state: AssistantVoiceState) = ElementPreview {
    AssistantVoiceBar(state, captions = emptyList(), onMute = {}, onHangUp = {}, onHide = {})
}

@PreviewsDayNight
@Composable
private fun AssistantVoiceTranscriptPreview() = ElementPreview {
    AssistantVoiceBar(
        state = AssistantVoiceState(AssistantVoicePhase.Connected, assistantName = "Avery"),
        captions = listOf(
            AssistantVoiceCaption(1, AssistantVoiceCaption.Role.User, "What can I make with carrots and potatoes?"),
            AssistantVoiceCaption(2, AssistantVoiceCaption.Role.Assistant, "You could make a simple soup with both."),
        ),
        onMute = {},
        onHangUp = {},
        onHide = {},
        audioOutputEnabled = true,
        onToggleAudioOutput = {},
    )
}

@PreviewsDayNight
@Composable
private fun AssistantCompactVoicePreview() = ElementPreview {
    AssistantVoiceBar(
        state = AssistantVoiceState(AssistantVoicePhase.Connected, assistantName = "Avery"),
        captions = emptyList(),
        onMute = {},
        onHangUp = {},
        onHide = {},
        compact = true,
        transparency = 35,
        audioOutputEnabled = false,
        onToggleAudioOutput = {},
    )
}

internal class AssistantActivityPreviewStates : PreviewParameterProvider<AssistantVoiceState> {
    private val activity = TalkActivity(
        connection = TalkActivity.Connection.READY,
        input = TalkActivity.Input(TalkActivity.InputPhase.LISTENING, true, 0, "capture", null),
        work = TalkActivity.Work(2, 1, 1),
        output = TalkActivity.Output(1, TalkActivity.OutputState.IDLE, null),
    )
    override val values = sequence {
        for (phase in TalkActivity.InputPhase.entries) yield(activity.copy(input = activity.input.copy(phase = phase)))
        for (state in TalkActivity.OutputState.entries) yield(activity.copy(output = activity.output.copy(state = state)))
        yield(activity.copy(input = activity.input.copy(available = false)))
    }.map { AssistantVoiceState(AssistantVoicePhase.Connected, activity = it, level = 0.65f) } +
        TalkInputOutcome.Outcome.entries.asSequence().map {
            AssistantVoiceState(
                AssistantVoicePhase.Connected,
                activity = activity,
                inputOutcome = TalkInputOutcome("capture", TalkInputOutcome.Scope.CAPTURE, it, null),
            )
        }
}

@PreviewsDayNight
@Composable
private fun AssistantActivityPreview(@PreviewParameter(AssistantActivityPreviewStates::class) state: AssistantVoiceState) = ElementPreview {
    AssistantVoiceBar(state, captions = emptyList(), onMute = {}, onHangUp = {}, onHide = {})
}

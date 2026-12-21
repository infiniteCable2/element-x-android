/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.graphics.Bitmap
import android.view.MotionEvent
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.callnative.impl.AssistantVoiceCaption
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Icon
import io.element.android.libraries.designsystem.theme.components.IconButton
import io.element.android.libraries.designsystem.theme.components.IconToggleButton
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions.Orientation
import io.element.android.x.R
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val assistantDotSize = 52.dp
private val assistantConfirmationCornerRadius = 16.dp

internal class AssistantDotPosition {
    private var horizontal by mutableFloatStateOf(1f)
    private var vertical by mutableFloatStateOf(0.86f)
    val isRight get() = horizontal >= 0.5f

    val isBottom get() = vertical >= 0.5f

    private var dragOrigin = Offset.Zero

    fun beginDrag() {
        dragOrigin = Offset(horizontal, vertical)
    }

    fun drag(displacement: Offset, travel: IntOffset) {
        if (travel.x > 0) horizontal = (dragOrigin.x + displacement.x / travel.x).coerceIn(0f, 1f)
        if (travel.y > 0) vertical = (dragOrigin.y + displacement.y / travel.y).coerceIn(0f, 1f)
    }

    fun offset(travel: IntOffset) = IntOffset(
        x = (travel.x * horizontal).roundToInt(),
        y = (travel.y * vertical).roundToInt(),
    )
}

internal enum class DotPart { Dot, Controls, Transcript, Confirmation, LockscreenPanel, StatusCard }

internal data class AssistantTouchablePanel(val bounds: Rect, val cornerRadiusPx: Float)

private class DotTouchGesture {
    private var start = Offset.Zero
    var pendingHold: Job? = null
    var dragging = false
        private set
    var finished = false
        private set

    fun finish() {
        finished = true
        pendingHold?.cancel()
        pendingHold = null
    }

    fun start(point: Offset) {
        finish()
        start = point
        dragging = false
        finished = false
    }

    fun update(point: Offset, slop: Float, move: (Offset) -> Unit) {
        if (!dragging && (point - start).getDistance() <= slop) return
        pendingHold?.cancel()
        pendingHold = null
        dragging = true
        move(point - start)
    }
}

// Order from the physical end while leaving text and individual buttons in the user's layout direction.
private object FromEnd : Arrangement.HorizontalOrVertical {
    override fun Density.arrange(totalSize: Int, sizes: IntArray, layoutDirection: LayoutDirection, outPositions: IntArray) =
        arrange(totalSize, sizes, outPositions)

    override fun Density.arrange(totalSize: Int, sizes: IntArray, outPositions: IntArray) {
        var end = totalSize
        for (index in sizes.indices) {
            end -= sizes[index]
            outPositions[index] = end
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun AssistantDot(
    avatar: Bitmap?,
    phase: AssistantVoicePhase?,
    actionLabel: String,
    onTap: () -> Unit,
    onDrag: (Offset) -> Unit,
    modifier: Modifier = Modifier,
    onDragStart: () -> Unit = {},
    signal: AssistantVoiceSignal? = null,
    repeatSpeech: Boolean = false,
    activityLabel: String? = null,
    showActivity: Boolean = false,
    onHold: (() -> Unit)? = null,
    holdLabel: String? = null,
    hasLiveVideo: Boolean = false,
    liveAvatar: (@Composable () -> Unit)? = null,
) {
    val config = LocalViewConfiguration.current
    val scope = rememberCoroutineScope()
    val gesture = remember { DotTouchGesture() }
    val move by rememberUpdatedState(onDrag)
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val status = if (repeatSpeech) stringResource(R.string.screen_assistant_repeat_speech) else phase?.let { stringResource(it.label()) }
    val colour by animateColorAsState((signal ?: AssistantVoiceSignal.Neutral).colour(), label = "Assistant dot outline")
    Box(
        modifier = modifier.size(assistantDotSize)
            .clip(CircleShape)
            .background(ElementTheme.colors.bgCanvasDefault)
            .then(if (!hasLiveVideo || repeatSpeech) Modifier.border(2.dp, colour, CircleShape) else Modifier)
            .combinedClickable(role = Role.Button, onClickLabel = actionLabel, onClick = onTap, onLongClickLabel = holdLabel, onLongClick = onHold)
            .semantics {
                contentDescription = activityLabel ?: status ?: actionLabel
                if (repeatSpeech) liveRegion = LiveRegionMode.Polite
            }
            .pointerInteropFilter { event ->
                val point = Offset(event.rawX, event.rawY)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        gesture.start(point)
                        onDragStart()
                        if (hold != null) {
                            gesture.pendingHold = scope.launch {
                                delay(config.longPressTimeoutMillis)
                                val action = hold ?: return@launch
                                gesture.finish()
                                action()
                            }
                        }
                    }
                    MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> if (!gesture.finished) {
                        gesture.update(point, config.touchSlop, move)
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            gesture.finish()
                            if (!gesture.dragging) {
                                if (event.eventTime - event.downTime >= config.longPressTimeoutMillis) hold?.invoke() else tap()
                            }
                        }
                    }
                    MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> gesture.finish()
                }
                true
            }
            .padding(if ((avatar == null && liveAvatar == null) || repeatSpeech) 4.dp else 0.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (repeatSpeech) {
            Text(
                text = stringResource(R.string.screen_assistant_repeat_speech_compact),
                modifier = Modifier.clearAndSetSemantics {},
                style = ElementTheme.typography.fontBodyXsMedium,
                color = ElementTheme.colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else if (avatar == null) {
            Icon(CompoundIcons.MicOn(), contentDescription = null)
        } else {
            Image(
                bitmap = remember(avatar) { avatar.asImageBitmap() },
                contentDescription = null,
                modifier = Modifier.fillMaxSize().clip(CircleShape),
                contentScale = ContentScale.Crop,
            )
        }
        if (!repeatSpeech) liveAvatar?.invoke()
        if (showActivity) AssistantActivityIndicator(Modifier.matchParentSize().padding(3.dp), ElementTheme.colors.iconPrimary)
    }
}

@Composable
internal fun AssistantDotSession(
    frame: AssistantVoiceOverlayState.Presentation,
    panels: AssistantOverlayPanels,
    orientation: Orientation,
    position: AssistantDotPosition,
    avatar: Bitmap?,
    transparency: Int,
    onToggleControls: () -> Unit,
    onToggleText: () -> Unit,
    onMute: () -> Unit,
    onToggleAudio: (() -> Unit)?,
    onHangUp: () -> Unit,
    onBounds: (DotPart, AssistantTouchablePanel?) -> Unit,
    confirmation: (@Composable () -> Unit)?,
    onOpenChat: (() -> Unit)? = null,
    liveAvatar: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state = frame.voice
    val talkStatus = state.talkStatus()
    val signal = talkStatus?.signal ?: state.phase.signal()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val maxControlsWidth = maxWidth.coerceAtMost(400.dp)
        val vertical = orientation == Orientation.Vertical
        val expandedDotSize = if (vertical) (64.dp * density.fontScale).coerceIn(64.dp, 88.dp) else assistantDotSize
        val controlsRadius = expandedDotSize / 2f
        val horizontalNameWidth = (maxControlsWidth - assistantDotSize - 16.dp - 48.dp * 4f).coerceIn(56.dp, 104.dp)
        val dotPx = with(density) { assistantDotSize.roundToPx() }
        val travel = IntOffset((constraints.maxWidth - dotPx).coerceAtLeast(0), (constraints.maxHeight - dotPx).coerceAtLeast(0))
        val maxTextHeight = (maxHeight * 0.48f).coerceAtMost(260.dp)
        val actionLabel = stringResource(
            if (panels.controlsOpen) R.string.screen_assistant_dot_close_controls else R.string.screen_assistant_dot_open_controls,
        )
        val dot: @Composable (Modifier, Boolean) -> Unit = { dotModifier, compact ->
            AssistantDot(
                avatar = avatar,
                phase = state.phase,
                actionLabel = actionLabel,
                onTap = onToggleControls,
                onHold = onOpenChat,
                holdLabel = stringResource(R.string.assistant_dot_chat),
                onDragStart = position::beginDrag,
                onDrag = { position.drag(it, travel) },
                signal = signal,
                activityLabel = talkStatus?.let { stringResource(state.displayLabel(it)) },
                showActivity = state.showActivity,
                repeatSpeech = compact && talkStatus == AssistantTalkStatus.RepeatSpeech,
                modifier = dotModifier,
                liveAvatar = liveAvatar,
                hasLiveVideo = liveAvatar != null && state.videoMemberId != null,
            )
        }
        Layout(content = {
            Box {
                if (!panels.controlsOpen) dot(dotTouchBounds(DotPart.Dot, assistantDotSize / 2f, onBounds), true)
            }
            Box {
                if (panels.controlsOpen) {
                    Surface(
                        modifier = dotTouchBounds(DotPart.Controls, controlsRadius, onBounds),
                        shape = RoundedCornerShape(controlsRadius),
                        color = ElementTheme.colors.bgCanvasDefault,
                        shadowElevation = 6.dp,
                    ) {
                        val identity: @Composable () -> Unit = {
                            Column(
                                modifier = if (vertical) Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 4.dp)
                                else Modifier.widthIn(min = 56.dp, max = horizontalNameWidth),
                                horizontalAlignment = if (vertical) Alignment.CenterHorizontally else Alignment.Start,
                            ) {
                                Text(
                                    text = state.assistantName ?: stringResource(R.string.screen_assistant_chat_title),
                                    style = ElementTheme.typography.fontBodySmMedium,
                                    color = ElementTheme.colors.textPrimary,
                                    textAlign = if (vertical) TextAlign.Center else TextAlign.Start,
                                    maxLines = if (vertical) 2 else 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = stringResource(state.displayLabel(talkStatus)),
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    style = ElementTheme.typography.fontBodyXsMedium,
                                    color = if (ElementTheme.isLightTheme) ElementTheme.colors.textSecondary else signal.colour(),
                                    textAlign = if (vertical) TextAlign.Center else TextAlign.Start,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        val actions: @Composable () -> Unit = {
                            AssistantMicrophoneButton(state, onMute)
                            AssistantAudioOutputButton(state.audioOutput?.available, onToggleAudio)
                            IconToggleButton(checked = panels.textOpen, onCheckedChange = { onToggleText() }) {
                                Icon(
                                    if (panels.textOpen) CompoundIcons.ChatSolid() else CompoundIcons.Chat(),
                                    stringResource(if (panels.textOpen) R.string.screen_assistant_dot_hide_text else R.string.screen_assistant_dot_show_text),
                                )
                            }
                        }
                        val hangUp: @Composable () -> Unit = {
                            IconButton(onClick = onHangUp) {
                                Icon(
                                    CompoundIcons.EndCall(),
                                    stringResource(R.string.screen_assistant_voice_hang_up),
                                    tint = ElementTheme.colors.iconCriticalPrimary,
                                )
                            }
                        }
                        if (vertical) {
                            Column(
                                Modifier.width(expandedDotSize),
                                verticalArrangement = if (position.isBottom) FromEnd else Arrangement.Top,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                dot(Modifier.size(expandedDotSize), false)
                                Column(
                                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    identity()
                                    actions()
                                }
                                hangUp()
                            }
                        } else {
                            Row(
                                horizontalArrangement = if (position.isRight) FromEnd else Arrangement.Absolute.Left,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                dot(Modifier.align(Alignment.Top), false)
                                Box(Modifier.padding(start = 8.dp, end = 4.dp)) { identity() }
                                Row(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState())) { actions() }
                                hangUp()
                            }
                        }
                    }
                }
            }
            Box(modifier = dotTouchBounds(DotPart.Transcript, assistantExpandedPanelCornerRadius, onBounds)) {
                AssistantVoiceBar(
                    state = state,
                    captions = frame.captions,
                    onMute = onMute,
                    onHangUp = onHangUp,
                    onHide = {},
                    spokenCaptionSequence = frame.spokenCaptionSequence,
                    audioOutputEnabled = state.audioOutput?.available,
                    toolboxReadOnly = frame.toolboxReadOnly,
                    transparency = transparency,
                    animateBand = false,
                    maxTranscriptHeight = maxTextHeight,
                    transcriptOnly = true,
                    transcriptOpen = panels.textOpen,
                    onCloseTranscript = onToggleText.takeUnless { panels.controlsOpen },
                )
            }
            Box {
                confirmation?.let {
                    Surface(
                        modifier = dotTouchBounds(DotPart.Confirmation, assistantConfirmationCornerRadius, onBounds),
                        shape = RoundedCornerShape(assistantConfirmationCornerRadius),
                        color = ElementTheme.colors.bgCanvasDefault,
                        shadowElevation = 6.dp,
                    ) { it() }
                }
            }
        }) { children, constraints ->
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val gap = 8.dp.roundToPx()
            val collapsedDot = children[0].measure(constraints.copy(minWidth = 0, minHeight = 0))
            val anchor = position.offset(travel)
            val right = position.isRight
            val controls = children[1].measure(constraints.copy(
                minWidth = 0, minHeight = 0,
                maxWidth = (if (vertical) width else maxOf(anchor.x + dotPx, width - anchor.x)).coerceAtMost(400.dp.roundToPx()),
                maxHeight = if (vertical) maxOf(anchor.y + dotPx, height - anchor.y) else height,
            ))
            val panelWidth = maxOf(collapsedDot.width, controls.width)
            val panelHeight = maxOf(collapsedDot.height, controls.height)
            val avatarPx = if (panels.controlsOpen) expandedDotSize.roundToPx() else dotPx
            val avatarX = anchor.x + (dotPx - avatarPx) / 2
            val avatarY = anchor.y + (dotPx - avatarPx) / 2
            val panelX = (if (!vertical && right) avatarX + avatarPx - panelWidth else avatarX).coerceIn(0, width - panelWidth)
            val panelY = (if (vertical && position.isBottom) avatarY + avatarPx - panelHeight else avatarY).coerceIn(0, height - panelHeight)
            val verticalRoom = maxOf(panelY - gap, height - panelY - panelHeight - gap, 0)
            val sideWidth = (if (right) panelX - gap else width - panelX - panelWidth - gap).coerceAtLeast(0)
            val transcript = children[2].measure(constraints.copy(
                minWidth = 0, minHeight = 0,
                maxWidth = (if (vertical) sideWidth else width).coerceAtMost(400.dp.roundToPx()),
                maxHeight = if (vertical) height else verticalRoom,
            ))
            val prompt = children[3].measure(constraints.copy(minWidth = 0, minHeight = 0))
            fun nextTo(textWidth: Int) = if (right) panelX - gap - textWidth else panelX + panelWidth + gap
            fun aboveOrBelow(textHeight: Int) = if (panelY >= textHeight + gap) panelY - gap - textHeight else panelY + panelHeight + gap
            layout(width, height) {
                collapsedDot.place(panelX, panelY)
                controls.place(panelX, panelY)
                if (vertical) {
                    transcript.place(nextTo(transcript.width).coerceIn(0, width - transcript.width), panelY.coerceIn(0, height - transcript.height))
                } else {
                    val textX = (if (right) panelX + panelWidth - transcript.width else panelX).coerceIn(0, width - transcript.width)
                    transcript.place(textX, aboveOrBelow(transcript.height).coerceIn(0, height - transcript.height))
                }
                prompt.place((width - prompt.width) / 2, (height - prompt.height) / 2)
            }
        }
    }
}

@Composable
internal fun dotTouchBounds(
    part: DotPart,
    cornerRadius: Dp,
    onBounds: (DotPart, AssistantTouchablePanel?) -> Unit,
): Modifier {
    val report by rememberUpdatedState(onBounds)
    val radiusPx = with(LocalDensity.current) { cornerRadius.toPx() }
    DisposableEffect(part) { onDispose { report(part, null) } }
    return Modifier.onGloballyPositioned {
        val bounds = it.boundsInWindow()
        report(part, bounds.takeUnless { it.isEmpty }?.let { AssistantTouchablePanel(it, radiusPx) })
    }
}

@PreviewsDayNight
@Composable
private fun AssistantDotPreview() = ElementPreview {
    AssistantDot(null, AssistantVoicePhase.Connecting, "Open controls", {}, {})
}

@PreviewsDayNight
@Composable
private fun AssistantDotRepeatPreview() = ElementPreview {
    AssistantDot(null, AssistantVoicePhase.Connected, "Open controls", {}, {}, signal = AssistantVoiceSignal.Ready, repeatSpeech = true)
}

@Composable
internal fun AssistantPointPreview(
    options: io.element.android.libraries.preferences.api.store.AssistantVoiceOptions,
    transparency: Int,
    name: String?,
) {
    val density = LocalDensity.current
    val caption = stringResource(R.string.assistant_dot_preview_text)
    androidx.compose.runtime.CompositionLocalProvider(
        LocalDensity provides androidx.compose.ui.unit.Density(density.density, density.fontScale * options.fontPercent / 100f),
    ) {
        // Use the real renderer and startup policy. Preview controls never operate an actual call.
        AssistantDotSession(
            frame = AssistantVoiceOverlayState.Presentation(
                voice = AssistantVoiceState(AssistantVoicePhase.Connected, assistantName = name),
                captions = listOf(AssistantVoiceCaption(1, AssistantVoiceCaption.Role.Assistant, caption)),
            ),
            panels = AssistantOverlayPanels.start(options.overlay),
            orientation = options.overlay.orientation,
            position = remember { AssistantDotPosition() },
            avatar = null,
            transparency = transparency,
            onToggleControls = {},
            onToggleText = {},
            onMute = {},
            onToggleAudio = {},
            onHangUp = {},
            onOpenChat = {},
            onBounds = { _, _ -> },
            confirmation = null,
            modifier = Modifier.fillMaxWidth().height(220.dp).background(ElementTheme.colors.bgSubtleSecondary)
                .clearAndSetSemantics { contentDescription = caption }.padding(12.dp),
        )
    }
}

@PreviewsDayNight
@Composable
private fun AssistantExpandedDotPreview() = ElementPreview {
    AssistantDotSession(
        frame = AssistantVoiceOverlayState.Presentation(
            voice = AssistantVoiceState(AssistantVoicePhase.Connected, assistantName = "Avery"),
            captions = listOf(AssistantVoiceCaption(1, AssistantVoiceCaption.Role.Assistant, "About twelve minutes.")),
        ),
        panels = AssistantOverlayPanels(controlsOpen = true, textOpen = true),
        orientation = Orientation.Horizontal,
        position = remember { AssistantDotPosition() },
        avatar = null,
        transparency = 0,
        onToggleControls = {},
        onToggleText = {},
        onMute = {},
        onToggleAudio = {},
        onHangUp = {},
        onBounds = { _, _ -> },
        confirmation = null,
        modifier = Modifier.size(width = 360.dp, height = 220.dp).padding(8.dp),
    )
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.graphics.Bitmap
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Icon
import io.element.android.libraries.designsystem.theme.components.IconButton
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions.Orientation
import io.element.android.x.R
import kotlin.math.roundToInt

internal val assistantDotSize = 52.dp

internal class AssistantDotPosition {
    private var horizontal by mutableFloatStateOf(1f)
    private var vertical by mutableFloatStateOf(0.86f)
    val isRight get() = horizontal >= 0.5f

    fun move(delta: Offset, travel: IntOffset) {
        if (travel.x > 0) horizontal = (horizontal + delta.x / travel.x).coerceIn(0f, 1f)
        if (travel.y > 0) vertical = (vertical + delta.y / travel.y).coerceIn(0f, 1f)
    }

    fun offset(travel: IntOffset) = IntOffset(
        x = if (isRight) travel.x else 0,
        y = (travel.y * vertical).roundToInt(),
    )
}

internal enum class DotPart { Dot, Controls, Transcript, Confirmation, LegacyPanel }

@Composable
internal fun AssistantDot(
    avatar: Bitmap?,
    phase: AssistantVoicePhase?,
    actionLabel: String,
    onTap: () -> Unit,
    onDrag: (Offset) -> Unit,
    modifier: Modifier = Modifier,
    signal: AssistantVoiceSignal? = null,
) {
    val move by rememberUpdatedState(onDrag)
    val status = phase?.let { stringResource(it.label()) }
    val colour by animateColorAsState((signal ?: AssistantVoiceSignal.Neutral).colour(), label = "Assistant dot outline")
    Box(
        modifier = modifier.size(assistantDotSize)
            .clip(CircleShape)
            .background(ElementTheme.colors.bgCanvasDefault)
            .border(2.dp, colour, CircleShape)
            .clickable(role = Role.Button, onClickLabel = actionLabel, onClick = onTap)
            .semantics { contentDescription = status ?: actionLabel }
            .pointerInput(Unit) {
                detectDragGestures { change, offset ->
                    change.consume()
                    move(offset)
                }
            }
            .padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (avatar == null) {
            Icon(CompoundIcons.MicOn(), contentDescription = null)
        } else {
            Image(
                bitmap = remember(avatar) { avatar.asImageBitmap() },
                contentDescription = null,
                modifier = Modifier.fillMaxSize().clip(CircleShape),
                contentScale = ContentScale.Crop,
            )
        }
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
    onBounds: (DotPart, Rect?) -> Unit,
    confirmation: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val state = frame.voice
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val dotPx = with(density) { assistantDotSize.roundToPx() }
        val travel = IntOffset((constraints.maxWidth - dotPx).coerceAtLeast(0), (constraints.maxHeight - dotPx).coerceAtLeast(0))
        val maxTextHeight = (maxHeight * 0.48f).coerceAtMost(260.dp)
        Layout(content = {
            Box {
                AssistantDot(
                    avatar = avatar,
                    phase = state.phase,
                    actionLabel = stringResource(
                        if (panels.controlsOpen) R.string.screen_assistant_dot_close_controls else R.string.screen_assistant_dot_open_controls,
                    ),
                    onTap = onToggleControls,
                    onDrag = { position.move(it, travel) },
                    signal = state.talkStatus()?.signal ?: state.phase.signal(),
                    modifier = dotTouchBounds(DotPart.Dot, onBounds),
                )
            }
            Box {
                if (panels.controlsOpen) {
                    Surface(
                        modifier = dotTouchBounds(DotPart.Controls, onBounds),
                        shape = RoundedCornerShape(24.dp),
                        color = ElementTheme.colors.bgCanvasDefault,
                        shadowElevation = 6.dp,
                    ) {
                        val actions: @Composable () -> Unit = {
                            AssistantMicrophoneButton(state, onMute)
                            AssistantAudioOutputButton(state.audioOutput?.available, onToggleAudio)
                            IconButton(onClick = onToggleText) {
                                Icon(
                                    if (panels.textOpen) CompoundIcons.ChevronDown() else CompoundIcons.ChevronUp(),
                                    stringResource(if (panels.textOpen) R.string.screen_assistant_dot_hide_text else R.string.screen_assistant_dot_show_text),
                                )
                            }
                            IconButton(onClick = onHangUp) {
                                Icon(
                                    CompoundIcons.EndCall(),
                                    stringResource(R.string.screen_assistant_voice_hang_up),
                                    tint = ElementTheme.colors.iconCriticalPrimary,
                                )
                            }
                        }
                        if (orientation == Orientation.Vertical) Column(Modifier.verticalScroll(rememberScrollState())) { actions() }
                        else Row(Modifier.horizontalScroll(rememberScrollState())) { actions() }
                    }
                }
            }
            Box(modifier = dotTouchBounds(DotPart.Transcript, onBounds)) {
                AssistantVoiceBar(
                    state = state,
                    captions = frame.captions,
                    onMute = onMute,
                    onHangUp = onHangUp,
                    onHide = {},
                    onOpenChat = {},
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
                        modifier = dotTouchBounds(DotPart.Confirmation, onBounds),
                        shape = RoundedCornerShape(16.dp),
                        color = ElementTheme.colors.bgCanvasDefault,
                        shadowElevation = 6.dp,
                    ) { it() }
                }
            }
        }) { children, constraints ->
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val gap = 8.dp.roundToPx()
            val sideWidth = (width - dotPx - gap).coerceAtLeast(0)
            val dot = children[0].measure(constraints.copy(minWidth = 0, minHeight = 0))
            val anchor = position.offset(travel)
            val right = position.isRight
            val verticalRoom = maxOf(anchor.y - gap, height - anchor.y - dot.height - gap, 0)
            val vertical = orientation == Orientation.Vertical
            val controls = children[1].measure(constraints.copy(
                minWidth = 0, minHeight = 0,
                maxWidth = if (vertical) dotPx.coerceAtMost(width) else sideWidth,
                maxHeight = if (vertical) verticalRoom else height,
            ))
            val transcript = children[2].measure(constraints.copy(
                minWidth = 0, minHeight = 0,
                maxWidth = (if (vertical) sideWidth else width).coerceAtMost(400.dp.roundToPx()),
                maxHeight = if (vertical) height else verticalRoom,
            ))
            val prompt = children[3].measure(constraints.copy(minWidth = 0, minHeight = 0))
            fun nextTo(panelWidth: Int) = if (right) anchor.x - gap - panelWidth else anchor.x + dot.width + gap
            fun aboveOrBelow(panelHeight: Int) = if (anchor.y >= panelHeight + gap) anchor.y - gap - panelHeight else anchor.y + dot.height + gap
            layout(width, height) {
                dot.place(anchor.x, anchor.y)
                if (vertical) {
                    controls.place(anchor.x, aboveOrBelow(controls.height).coerceIn(0, height - controls.height))
                    transcript.place(nextTo(transcript.width).coerceIn(0, width - transcript.width), anchor.y.coerceIn(0, height - transcript.height))
                } else {
                    controls.place(nextTo(controls.width).coerceIn(0, width - controls.width), anchor.y.coerceIn(0, height - controls.height))
                    val textX = if (right) width - transcript.width else 0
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
    onBounds: (DotPart, Rect?) -> Unit,
): Modifier {
    val report by rememberUpdatedState(onBounds)
    DisposableEffect(part) { onDispose { report(part, null) } }
    return Modifier.onGloballyPositioned {
        val bounds = it.boundsInWindow()
        report(part, bounds.takeUnless { rect -> rect.isEmpty })
    }
}

@PreviewsDayNight
@Composable
private fun AssistantDotPreview() = ElementPreview {
    AssistantDot(null, AssistantVoicePhase.Connecting, "Open controls", {}, {})
}

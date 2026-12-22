/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.messages.impl.messagecomposer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.EditText
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.messages.impl.R
import io.element.android.features.messages.impl.speech.ComposerDictation
import io.element.android.features.messages.impl.timeline.activity.LocalChatActivity
import io.element.android.features.messages.impl.timeline.activity.StopFeedback
import io.element.android.libraries.designsystem.components.media.drawWaveform
import io.element.android.libraries.designsystem.theme.components.Icon
import io.element.android.libraries.designsystem.theme.components.IconButton
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.textcomposer.model.TextEditorState
import io.element.android.libraries.textcomposer.model.VoiceMessageRecorderEvent
import io.element.android.libraries.textcomposer.model.VoiceMessageState
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.libraries.ui.utils.time.formatShort
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.time.Duration

private enum class CaptureMode(val label: Int) {
    Voice(R.string.common_capture_voice),
    Video(R.string.common_capture_video),
    Dictation(R.string.common_capture_dictation),
}

@Composable
internal fun CaptureControls(
    state: MessageComposerState,
    hasText: Boolean,
    voice: VoiceMessageState,
    recording: io.element.android.features.messages.api.timeline.voicemessages.composer.CapturedVoice?,
    video: FrontVideoCapture,
    clearVoice: () -> Unit,
    record: (VoiceMessageRecorderEvent) -> Unit,
    sendVoice: () -> Unit,
    send: () -> Unit,
    dictation: ComposerDictation = remember(state.capturePreferenceKey) { ComposerDictation() },
) {
    val context = LocalContext.current
    val root = LocalView.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { context.getSharedPreferences("composer_capture_modes", Context.MODE_PRIVATE) }
    val key = state.capturePreferenceKey
    var mode by remember(key) { mutableStateOf(CaptureMode.entries.firstOrNull { it.name == prefs.getString(key, null) } ?: CaptureMode.Voice) }
    var menu by remember { mutableStateOf(false) }
    DisposableEffect(dictation) { onDispose { dictation.close(discard = false) } }
    fun error() {
        Toast.makeText(context, R.string.error_local_transcript, Toast.LENGTH_SHORT).show()
    }
    var pendingStart by remember(key) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun startDictation() {
        if (Build.VERSION.SDK_INT < 31) return error()
        pendingStart?.cancel()
        pendingStart = scope.launch {
            state.textEditorState.requestFocus()
            withFrameNanos { }
            val editor = root.rootView.findFocus() as? EditText
            if (editor == null || !state.textEditorState.hasFocus()) error() else dictation.start(context, editor, ::error)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed && mode == CaptureMode.Dictation) startDictation()
    }
    fun startVideo() {
        video.start(onClip = { file, duration, quick ->
            state.eventSink(MessageComposerEvent.AddCapture(file, "video/mp4", duration, null, isVideoNote = true) {
                file.delete()
                if (quick) send()
            })
        }, onFailure = { Toast.makeText(context, R.string.error_capture_video, Toast.LENGTH_SHORT).show() })
    }
    val videoPermissions = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    val grantVideo = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (mode == CaptureMode.Video && videoPermissions.all { result[it] == true }) startVideo()
    }
    val idle = voice is VoiceMessageState.Idle && !dictation.active && video.camera == null
    var sendAfterCopy by remember(key) { mutableStateOf(false) }
    var gather by remember(key) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(recording?.file, gather) {
        if (gather && recording != null) {
            gather = false
            val submit = sendAfterCopy
            sendAfterCopy = false
            state.eventSink(MessageComposerEvent.AddCapture(recording.file, recording.mime, recording.durationMs, recording.waveform) {
                clearVoice()
                if (submit) send()
            })
        }
    }
    androidx.compose.runtime.LaunchedEffect(voice is VoiceMessageState.Idle) {
        if (voice is VoiceMessageState.Idle) sendAfterCopy = false
    }
    val canSend = hasText || state.captureParts.isNotEmpty() || voice is VoiceMessageState.Preview
    fun tap() {
        when {
            video.camera != null -> video.stop()
            dictation.active -> dictation.pause()
            voice is VoiceMessageState.Recording -> record(VoiceMessageRecorderEvent.Stop)
            voice is VoiceMessageState.Preview -> Unit
            mode == CaptureMode.Dictation -> {
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startDictation()
                else permission.launch(Manifest.permission.RECORD_AUDIO)
            }
            mode == CaptureMode.Video -> {
                if (videoPermissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) startVideo()
                else grantVideo.launch(videoPermissions)
            }
            else -> {
                sendAfterCopy = false
                gather = true
                record(VoiceMessageRecorderEvent.Start)
            }
        }
    }
    val holdStart by rememberUpdatedState<() -> Boolean> {
        val needed = if (mode == CaptureMode.Video) videoPermissions else arrayOf(Manifest.permission.RECORD_AUDIO)
        if (!idle || state.captureBusy) false else if (needed.any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            // A permission dialog ends the gesture. A fresh press starts the recording after the grant.
            false
        } else {
            if (mode == CaptureMode.Voice) {
                sendAfterCopy = false
                gather = hasText || state.captureParts.isNotEmpty()
                record(VoiceMessageRecorderEvent.StartQuick)
            } else tap()
            true
        }
    }
    val holdEnd by rememberUpdatedState<(Boolean, Boolean) -> Unit> { cancel, single ->
        if (mode == CaptureMode.Voice) {
            if (cancel) gather = false
            record(if (cancel) VoiceMessageRecorderEvent.Cancel else if (single) VoiceMessageRecorderEvent.StopAndSend else VoiceMessageRecorderEvent.Stop)
        } else if (mode == CaptureMode.Video) video.stop(cancel = cancel, send = single)
        else {
            if (!dictation.active) pendingStart?.cancel()
            if (cancel) dictation.close(discard = true) else dictation.pause(if (single) send else null)
        }
    }
    val empty by rememberUpdatedState(!hasText && state.captureParts.isEmpty())
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        when {
            dictation.active -> RecordingIndicator { dictation.levels }
            voice is VoiceMessageState.Recording -> RecordingIndicator(voice.duration) { voice.levels }
            video.camera != null -> RecordingIndicator(video.duration) { video.levels }
        }
        Box {
            val label = stringResource(R.string.action_capture_mode)
            val canChoose by rememberUpdatedState(idle && !state.captureBusy && !dictation.finishing)
            IconButton(
                onClick = ::tap,
                enabled = !state.captureBusy && voice !is VoiceMessageState.Preview && !dictation.finishing && (video.camera == null || video.ready),
                modifier = Modifier.size(48.dp)
                    .semantics {
                        if (canChoose) customActions = listOf(CustomAccessibilityAction(label) { menu = true; true })
                    }
                    .pointerInput(key) {
                        val swipeDistance = maxOf(18.dp.toPx(), viewConfiguration.touchSlop)
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            if (!canChoose) return@awaitEachGesture
                            val single = empty
                            val early = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.singleOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                                    val delta = change.position - down.position
                                    if (event.changes.size > 1 || change.isConsumed) {
                                        change.consume()
                                        return@withTimeoutOrNull true
                                    }
                                    if (-delta.y >= swipeDistance && -delta.y > abs(delta.x)) {
                                        change.consume()
                                        menu = true
                                        return@withTimeoutOrNull true
                                    }
                                    if (abs(delta.x) >= swipeDistance || delta.y >= swipeDistance) {
                                        change.consume()
                                        return@withTimeoutOrNull true
                                    }
                                    if (!change.pressed) return@withTimeoutOrNull false
                                }
                                @Suppress("UNREACHABLE_CODE")
                                false
                            }
                            // The IconButton handles a regular tap. Only swipe or hold takes ownership.
                            if (early == false) return@awaitEachGesture
                            val held = early == null && canChoose && holdStart()
                            var ended = !held
                            try {
                                if (currentEvent.changes.none { it.pressed }) return@awaitEachGesture
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ended && (event.changes.size > 1 || change.position.x < down.position.x - 72.dp.toPx())) {
                                        ended = true
                                        holdEnd(true, single)
                                    }
                                    change.consume()
                                    if (!change.pressed) {
                                        if (!ended) holdEnd(false, single)
                                        ended = true
                                        break
                                    }
                                } while (true)
                            } finally {
                                if (!ended) holdEnd(true, single)
                            }
                        }
                    },
            ) {
                val icon = when {
                    !idle -> CompoundIcons.PauseSolid()
                    mode == CaptureMode.Dictation -> CompoundIcons.TextFormatting()
                    mode == CaptureMode.Video -> CompoundIcons.VideoCall()
                    else -> CompoundIcons.MicOnSolid()
                }
                Icon(imageVector = icon, contentDescription = stringResource(if (idle) mode.label else CommonStrings.a11y_pause))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                CaptureMode.entries.forEach { item ->
                    DropdownMenuItem(text = { Text(stringResource(item.label)) }, onClick = {
                        menu = false
                        mode = item
                        prefs.edit().putString(key, item.name).apply()
                    })
                }
            }
        }
        val activity = LocalChatActivity.current
        val stop = activity?.quickStop
        // Sendability ignores whitespace. A stop, however, requires an actually empty editor.
        val multiple = activity?.let { it.pinned && it.tasks.any(it::canSelectStop) } == true
        val emptyEditor = (stop != null || multiple) && when (val editor = state.textEditorState) {
            is TextEditorState.Markdown -> editor.state.text.value().isEmpty()
            is TextEditorState.Rich -> editor.richTextEditorState.messageMarkdown.isEmpty()
        }
        val allowStop = emptyEditor && idle && !canSend && !sendAfterCopy && !dictation.finishing &&
            !state.captureBusy && pendingStart?.isActive != true && !menu
        DisposableEffect(activity, allowStop, multiple) {
            onDispose { activity?.chooseStop = false }
        }
        if (activity != null && (stop != null || multiple) && allowStop) {
            val feedback = stop?.let { activity.feedback(it) }
            val pending = feedback == StopFeedback.PENDING
            val label = when (feedback) {
                StopFeedback.PENDING -> stringResource(R.string.nova_progress_stopping)
                StopFeedback.UNCONFIRMED -> stringResource(R.string.nova_progress_stop) + ", " + stringResource(R.string.nova_progress_ask)
                else -> stringResource(R.string.nova_progress_stop)
            }
            IconButton(
                onClick = {
                    if (stop != null) activity.stopFromComposer(stop) else activity.chooseStop = true
                },
                enabled = !pending,
                modifier = Modifier.size(48.dp).semantics { contentDescription = label },
            ) {
                val colors = ElementTheme.colors
                Box(
                    Modifier.size(36.dp).background(if (pending) colors.textSecondary else colors.textPrimary, CircleShape),
                    contentAlignment = androidx.compose.ui.Alignment.Center,
                ) {
                    Box(Modifier.size(13.dp).background(colors.bgCanvasDefault, androidx.compose.foundation.shape.RoundedCornerShape(2.dp)))
                }
            }
        } else {
            val sendEnabled = !state.captureBusy && (canSend || !idle) &&
                !sendAfterCopy && !dictation.finishing && (video.camera == null || video.ready)
            IconButton(
                onClick = {
                    if (video.camera != null) video.stop(send = true)
                    else if (dictation.active) dictation.pause(send)
                    else if (voice is VoiceMessageState.Recording) {
                        if (!sendAfterCopy) {
                            sendAfterCopy = true
                            gather = true
                            record(VoiceMessageRecorderEvent.Stop)
                        }
                    }
                    else if (voice is VoiceMessageState.Preview && recording != null && (hasText || state.captureParts.isNotEmpty())) {
                        state.eventSink(MessageComposerEvent.AddCapture(recording.file, recording.mime, recording.durationMs, recording.waveform) {
                            clearVoice()
                            send()
                        })
                    } else if (voice is VoiceMessageState.Preview) sendVoice()
                    else send()
                },
                enabled = sendEnabled,
            ) {
                Icon(
                    imageVector = CompoundIcons.SendSolid(),
                    contentDescription = stringResource(CommonStrings.action_send_message),
                    modifier = Modifier.size(36.dp).background(
                        if (sendEnabled) ElementTheme.colors.bgAccentRest else ElementTheme.colors.bgSubtlePrimary,
                        CircleShape,
                    ).padding(7.dp),
                    tint = if (sendEnabled) ElementTheme.colors.iconOnSolidPrimary else ElementTheme.colors.iconQuaternary,
                )
            }
        }
    }
}

@Composable
internal fun RowScope.RecordingIndicator(duration: Duration? = null, levels: () -> List<Float>) {
    if (duration != null) {
        Text(
            text = duration.formatShort(),
            style = ElementTheme.typography.fontBodySmMedium,
            color = ElementTheme.colors.textSecondary,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
    val color = ElementTheme.colors.iconSecondary
    Canvas(Modifier.weight(1f).height(22.dp)) {
        drawCaptureLevels(levels(), color, live = true)
    }
}

internal fun DrawScope.drawCaptureLevels(levels: List<Float>, color: androidx.compose.ui.graphics.Color, live: Boolean) {
    if (size.width <= 0f || size.height <= 0f) return
    val bars = (size.width / 4.dp.toPx()).toInt().coerceIn(1, 128)
    val samples = object : AbstractList<Float>() {
        override val size = bars
        override fun get(index: Int): Float = when {
            levels.isEmpty() -> 0f
            live -> levels.getOrNull(levels.size - bars + index) ?: 0f
            else -> levels[index * levels.size / bars]
        }
    }
    val pitch = (size.width / bars).toDp()
    drawWaveform(samples, size, SolidColor(color), linePadding = pitch - 2.dp)
}

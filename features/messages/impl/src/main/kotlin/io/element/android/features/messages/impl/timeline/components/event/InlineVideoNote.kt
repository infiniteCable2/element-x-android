// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.components.event

import android.annotation.SuppressLint
import android.view.LayoutInflater
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import io.element.android.libraries.designsystem.theme.components.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import androidx.media3.ui.PlayerView
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.messages.impl.R
import io.element.android.features.messages.impl.timeline.model.event.TranscriptMedia
import io.element.android.libraries.designsystem.theme.components.Icon
import io.element.android.libraries.designsystem.theme.components.IconButton
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.libraries.ui.utils.a11y.isTalkbackActive
import io.element.android.libraries.ui.utils.time.formatShort
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

@Composable
internal fun InlineVideoNote(
    id: NoteId,
    media: TranscriptMedia,
    bytes: Long?,
    duration: Long,
    onLongClick: (() -> Unit)? = null,
) {
    val notes = LocalVideoNotes.current ?: return
    var visible by remember(id) { mutableStateOf(false) }
    val talkback = isTalkbackActive()
    val expanded = notes.active == id && notes.fullscreen
    DisposableEffect(notes, id) { onDispose { notes.leave(id) } }
    LaunchedEffect(notes, id, visible, expanded, talkback) {
        if (!expanded) {
            if (!visible) notes.leave(id)
            else if (!talkback) {
                delay(500)
                notes.auto(id, media, bytes)
            }
        }
    }
    Box(
        Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)).onGloballyPositioned {
            val rect = it.boundsInWindow()
            visible = it.size.height > 0 && rect.height >= it.size.height * 0.65f && rect.width >= it.size.width * 0.65f
        },
    ) {
        if (!expanded) VideoSurface(id, media, notes, duration, onLongClick)
    }
    if (expanded) {
        Dialog(onDismissRequest = notes::minimize, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box(Modifier.fillMaxSize().background(Color.Black)) { VideoSurface(id, media, notes, duration, null) }
        }
    }
}

@SuppressLint("UnsafeOptInUsageError")
@Composable
private fun VideoSurface(id: NoteId, media: TranscriptMedia, notes: VideoNotePlayer, duration: Long, onLongClick: (() -> Unit)?) {
    val active = notes.active == id
    val player = if (active) notes.player else null
    val loading = active && player == null
    val preview = active && notes.preview
    val full = active && notes.fullscreen
    val failed = notes.failed == id
    val pause = active && !preview && notes.playing
    val length = if (active && notes.duration > 0L) notes.duration else duration
    val position = if (active && !preview) notes.position else notes.savedPosition(id)
    val action = stringResource(
        when {
            failed -> R.string.a11y_video_note_retry
            loading -> R.string.a11y_video_note_loading
            pause -> CommonStrings.a11y_pause
            length > 0 && position >= length -> R.string.a11y_video_note_replay
            else -> R.string.a11y_video_note_sound
        },
    )
    val shade = Color.Black.copy(alpha = 0.65f)
    Box(Modifier.fillMaxSize()) {
        if (player != null) {
            AndroidView(
                factory = { LayoutInflater.from(it).inflate(R.layout.view_video_note, null) as PlayerView },
                modifier = Modifier.fillMaxSize(),
                onRelease = { it.player = null },
                update = { it.player = player },
            )
        }
        Box(
            Modifier.fillMaxSize().combinedClickable(
                role = Role.Button,
                onClickLabel = action,
                onLongClick = onLongClick,
                onClick = { notes.toggle(id, media) },
            ).semantics { contentDescription = action },
            contentAlignment = Alignment.Center,
        ) {
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp))
            } else if (failed) {
                Text(action, color = Color.White, modifier = Modifier.background(shade).padding(6.dp))
            } else if (!active) {
                Icon(CompoundIcons.PlaySolid(), contentDescription = null, tint = Color.White,
                    modifier = Modifier.size(44.dp).background(shade, RoundedCornerShape(50)).padding(10.dp))
            }
        }
        val badge = if (preview) stringResource(R.string.a11y_video_note_muted) else (length - position).coerceAtLeast(0L).milliseconds.formatShort()
        if (preview || length > 0L) {
            Text(
                badge, color = Color.White, maxLines = 1, style = ElementTheme.typography.fontBodySmMedium,
                modifier = Modifier.align(Alignment.TopStart).padding(start = 6.dp, end = 46.dp, top = 5.dp)
                    .background(shade, RoundedCornerShape(8.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = if (full) 8.dp else 24.dp)
                .then(if (active && !preview) Modifier.background(shade) else Modifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (player != null && !preview) {
                IconButton(onClick = { notes.toggle(id, media) }, modifier = Modifier.size(48.dp)) {
                    Icon(if (pause) CompoundIcons.PauseSolid() else CompoundIcons.PlaySolid(), contentDescription = action, tint = Color.White)
                }
                val seek = stringResource(R.string.a11y_video_note_position)
                var target by remember(player) { mutableStateOf<Float?>(null) }
                Slider(
                    value = target ?: position.toFloat().coerceIn(0f, length.coerceAtLeast(1L).toFloat()),
                    valueRange = 0f..length.coerceAtLeast(1L).toFloat(),
                    onValueChange = { target = it },
                    onValueChangeFinish = {
                        target?.let { notes.seek(it.toLong()) }
                        target = null
                    },
                    useCustomLayout = true,
                    colors = androidx.compose.material3.SliderDefaults.colors(
                        thumbColor = Color.White,
                        activeTrackColor = Color.White,
                        inactiveTrackColor = Color.White.copy(alpha = 0.45f),
                    ),
                    enabled = length > 0,
                    modifier = Modifier.weight(1f).semantics { contentDescription = seek },
                )
            } else {
                androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            }
            IconButton(
                onClick = { if (full) notes.minimize() else notes.expand(id, media) },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    painterResource(R.drawable.ic_note_fullscreen),
                    contentDescription = stringResource(if (full) R.string.a11y_video_note_close else R.string.a11y_video_note_full),
                    tint = Color.White,
                    modifier = Modifier.size(32.dp).background(shade, RoundedCornerShape(50)).padding(6.dp),
                )
            }
        }
    }
}

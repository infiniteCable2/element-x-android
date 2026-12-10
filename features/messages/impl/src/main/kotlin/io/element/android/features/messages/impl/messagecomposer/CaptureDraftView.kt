// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.messages.impl.R
import io.element.android.libraries.designsystem.theme.components.Icon
import io.element.android.libraries.designsystem.theme.components.IconButton
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.ui.strings.CommonStrings

@Composable
internal fun CaptureDraftView(state: MessageComposerState) {
    var preview by remember(state.capturePreferenceKey) { mutableStateOf<Uri?>(null) }
    if (state.captureParts.isEmpty()) return
    Column(Modifier.padding(horizontal = 12.dp).heightIn(max = 164.dp).verticalScroll(rememberScrollState())) {
        Text(text = stringResource(R.string.common_capture_draft) + " · " + state.captureParts.size, style = ElementTheme.typography.fontBodySmMedium)
        if (state.interruptedSend) {
            Text(stringResource(R.string.capture_check_delivery))
            Row {
                androidx.compose.material3.TextButton(onClick = { state.eventSink(MessageComposerEvent.CheckInterruptedSend(true)) }) {
                    Text(stringResource(R.string.capture_already_sent))
                }
                androidx.compose.material3.TextButton(onClick = { state.eventSink(MessageComposerEvent.CheckInterruptedSend(false)) }) {
                    Text(stringResource(R.string.capture_still_unsent))
                }
            }
        }
        state.captureParts.forEach { part ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                val label = when {
                    part.text != null -> part.text
                    part.displayName != null -> part.displayName
                    part.voice -> stringResource(R.string.common_capture_voice)
                    part.mime?.startsWith("video/") != true -> part.mime.orEmpty()
                    else -> stringResource(R.string.common_capture_video)
                }
                Text(
                    text = if (part.durationMs > 0) label + " · " + android.text.format.DateUtils.formatElapsedTime(part.durationMs / 1000) else label,
                    modifier = Modifier.weight(1f).clickable(enabled = part.mime?.substringBefore('/') in setOf("audio", "video")) {
                        preview = state.captureUri(part)
                    }.padding(vertical = 6.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(onClick = { state.eventSink(MessageComposerEvent.RemoveCapture(part.id)) }, enabled = !state.captureBusy) {
                    Icon(imageVector = CompoundIcons.Close(), contentDescription = stringResource(CommonStrings.action_remove))
                }
            }
        }
    }
    preview?.let { CapturePreview(it) { preview = null } }
}

@OptIn(UnstableApi::class)
@Composable
private fun CapturePreview(uri: Uri, close: () -> Unit) {
    val context = LocalContext.current
    val player = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    AlertDialog(
        onDismissRequest = close,
        text = {
            AndroidView(factory = { PlayerView(it).apply { this.player = player; controllerShowTimeoutMs = 0 } }, modifier = Modifier.height(180.dp))
        },
        confirmButton = {
            IconButton(onClick = close) { Icon(imageVector = CompoundIcons.Close(), contentDescription = stringResource(CommonStrings.action_close)) }
        },
    )
}

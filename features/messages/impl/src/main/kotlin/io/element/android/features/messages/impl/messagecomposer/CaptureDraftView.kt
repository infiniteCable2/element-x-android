// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.messages.impl.R
import io.element.android.libraries.designsystem.theme.components.Icon
import io.element.android.libraries.designsystem.theme.components.IconButton
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.ui.strings.CommonStrings

@Composable
internal fun CaptureDraftView(state: MessageComposerState) {
    if (state.captureParts.isEmpty() || state.mode.isEditing) return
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
                if (part.mime?.startsWith("video/") == true) {
                    DraftVideoThumbnail(state.captureUri(part), onClick = {
                        if (!state.captureBusy) state.eventSink(MessageComposerEvent.OpenDraftMedia(part.id))
                    })
                }
                Text(
                    text = buildString {
                        append(label)
                        if (part.durationMs > 0) append(" · ").append(android.text.format.DateUtils.formatElapsedTime(part.durationMs / 1000))
                        if (!part.caption.isNullOrBlank()) append('\n').append(part.caption)
                    },
                    modifier = Modifier.weight(1f).clickable(enabled = part.mime != null && !state.captureBusy) {
                        state.eventSink(MessageComposerEvent.OpenDraftMedia(part.id))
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
}

@Suppress("DEPRECATION")
@Composable
private fun DraftVideoThumbnail(uri: Uri?, onClick: () -> Unit) {
    val frame by produceState<Bitmap?>(null, uri) {
        val path = uri?.path ?: return@produceState
        value = withContext(Dispatchers.IO) {
            ThumbnailUtils.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND)
        }
    }
    Box(
        modifier = Modifier.padding(end = 8.dp).size(width = 64.dp, height = 48.dp)
            .clip(RoundedCornerShape(6.dp)).background(Color.Black).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        frame?.let { Image(it.asImageBitmap(), null, Modifier.matchParentSize(), contentScale = ContentScale.Fit) }
        Icon(imageVector = CompoundIcons.PlaySolid(), contentDescription = stringResource(CommonStrings.a11y_play),
            tint = Color.White, modifier = Modifier.size(20.dp))
    }
}


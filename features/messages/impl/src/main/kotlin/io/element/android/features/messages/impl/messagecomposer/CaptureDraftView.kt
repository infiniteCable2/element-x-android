// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import coil3.compose.AsyncImage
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
import androidx.compose.foundation.layout.padding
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
    val frames = androidx.compose.runtime.remember(state.capturePreferenceKey) { android.util.LruCache<Uri, Bitmap>(8) }
    androidx.compose.runtime.LaunchedEffect(state.captureParts) {
        val retained = state.captureParts.filter { it.mime != null }.mapNotNull { state.captureUri(it) }.toSet()
        frames.snapshot().keys.filterNot(retained::contains).forEach { frames.remove(it) }
    }
    if (state.captureParts.isEmpty() || state.mode.isEditing) return
    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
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
        val tileHeight = 88.dp
        LazyRow(modifier = Modifier.height(tileHeight), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(state.captureParts, key = { _, part -> part.id }) { index, part ->
                val label = when {
                    part.text != null -> part.text
                    part.isVideoNote -> stringResource(R.string.common_capture_video)
                    part.voice -> stringResource(R.string.common_capture_voice)
                    else -> part.displayName ?: part.mime.orEmpty()
                }
                val remove = stringResource(R.string.capture_remove_part, index + 1, label)
                val canChange = !state.captureBusy && !state.interruptedSend
                Box(Modifier.size(width = 116.dp, height = tileHeight).clip(RoundedCornerShape(8.dp))
                    .background(ElementTheme.colors.bgSubtleSecondary)) {
                    val open = Modifier.fillMaxSize().clickable(enabled = part.mime != null && canChange) {
                        state.eventSink(MessageComposerEvent.OpenDraftMedia(part.id))
                    }.semantics { contentDescription = label }
                    DraftMediaTile(
                        state.captureUri(part).takeIf { part.mime != null }, part.mime, label, open,
                        waveform = part.waveform,
                        frames = frames,
                    )
                    if (part.durationMs > 0) {
                        Text(
                            android.text.format.DateUtils.formatElapsedTime(part.durationMs / 1000),
                            modifier = Modifier.align(Alignment.BottomEnd).background(Color.Black.copy(alpha = 0.72f))
                                .padding(horizontal = 4.dp),
                            color = Color.White, style = ElementTheme.typography.fontBodySmMedium,
                        )
                    }
                    IconButton(onClick = { state.eventSink(MessageComposerEvent.RemoveCapture(part.id)) }, enabled = canChange,
                        modifier = Modifier.align(Alignment.TopEnd).size(48.dp)) {
                        Icon(imageVector = CompoundIcons.Close(), contentDescription = remove, tint = Color.White,
                            modifier = Modifier.size(22.dp).background(Color.Black.copy(alpha = 0.72f), CircleShape).padding(3.dp))
                    }
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
internal fun DraftMediaTile(
    uri: Uri?,
    mime: String?,
    label: String,
    modifier: Modifier = Modifier,
    waveform: List<Float> = emptyList(),
    frames: android.util.LruCache<Uri, Bitmap>? = null,
) {
    Box(modifier, contentAlignment = Alignment.Center) {
        when {
            mime?.startsWith("image/") == true -> AsyncImage(
                model = uri, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            )
            mime?.startsWith("video/") == true -> {
                val frame by androidx.compose.runtime.key(uri) {
                    produceState<Bitmap?>(uri?.let { frames?.get(it) }, uri) {
                        if (value != null || uri == null) return@produceState
                        val path = uri.path ?: return@produceState
                        value = withContext(Dispatchers.IO) {
                            ThumbnailUtils.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND)
                        }?.also { frames?.put(uri, it) }
                    }
                }
                frame?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                Icon(imageVector = CompoundIcons.PlaySolid(), contentDescription = null, tint = Color.White,
                    modifier = Modifier.size(28.dp).background(Color.Black.copy(alpha = 0.64f), CircleShape).padding(5.dp))
            }
            waveform.isNotEmpty() -> {
                val color = ElementTheme.colors.iconPrimary
                Canvas(Modifier.fillMaxSize().padding(12.dp)) {
                    val bars = minOf(waveform.size, 24)
                    for (i in 0 until bars) {
                        val x = size.width * (i + 0.5f) / bars
                        val amplitude = size.height * waveform[i * waveform.size / bars].coerceIn(0.06f, 1f) / 2
                        drawLine(color, Offset(x, center.y - amplitude), Offset(x, center.y + amplitude), strokeWidth = 2.dp.toPx())
                    }
                }
            }
            mime != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(CompoundIcons.Document(), contentDescription = null, modifier = Modifier.size(24.dp))
                Text(label, modifier = Modifier.padding(horizontal = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = ElementTheme.typography.fontBodySmMedium)
            }
            else -> Text(label, modifier = Modifier.padding(horizontal = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = ElementTheme.typography.fontBodySmMedium)
        }
    }
}


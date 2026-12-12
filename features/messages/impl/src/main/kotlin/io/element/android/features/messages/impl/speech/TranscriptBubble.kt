/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.messages.impl.speech

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.messages.impl.R
import io.element.android.features.messages.impl.timeline.model.event.TranscriptMedia
import io.element.android.libraries.designsystem.theme.components.HorizontalDivider
import io.element.android.libraries.designsystem.theme.components.Icon
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.ui.common.layout.ContentAvoidingLayoutData

private val LocalTimestampedPlayer = compositionLocalOf { false }

@Composable
internal fun TranscriptBubble(
    attachment: TranscriptMedia,
    enabled: Boolean,
    onContentLayoutChange: (ContentAvoidingLayoutData) -> Unit,
    itemKey: Any = attachment.mediaSource,
    player: @Composable () -> Unit,
) {
    if (!enabled || LocalTimestampedPlayer.current) {
        player()
        return
    }
    TranscriptLayout(attachment, itemKey, false, onContentLayoutChange, player)
}

@Composable
internal fun TimestampedTranscriptLayout(itemKey: Any, attachment: TranscriptMedia, content: @Composable () -> Unit) {
    TranscriptLayout(attachment, itemKey, true, {}) {
        CompositionLocalProvider(LocalTimestampedPlayer provides true) { content() }
    }
}

@Composable
private fun TranscriptLayout(
    attachment: TranscriptMedia,
    itemKey: Any,
    timestamped: Boolean,
    onContentLayoutChange: (ContentAvoidingLayoutData) -> Unit,
    player: @Composable () -> Unit,
) {
    val service = LocalAudioTranscriptService.current
    if (service == null || Build.VERSION.SDK_INT < 33) {
        player()
        return
    }
    val context = LocalContext.current.applicationContext
    val key = TranscriptKey(attachment.mediaSource, java.util.Locale.getDefault().toLanguageTag())
    val registry = service.transcripts
    val expanded = androidx.compose.runtime.remember(registry, itemKey, key) {
        androidx.compose.runtime.derivedStateOf { registry.expanded(itemKey, key) }
    }
    fun toggle() {
        val opening = !expanded.value
        registry.setExpanded(itemKey, key, opening)
        if (opening) registry.request(key) { service.transcribe(context, attachment, key.locale) }
    }

    // Timestamp and player form one measurement unit. A long result cannot widen or reposition them.
    Layout(
        modifier = Modifier.onSizeChanged { onContentLayoutChange(ContentAvoidingLayoutData(contentWidth = it.width, contentHeight = it.height)) },
        content = {
            Box {
                player()
                // A real overlay takes precedence over the underlying clickable video. Minimum
                // touch-target expansion alone loses to a direct hit on that overlapping sibling.
                Box(Modifier.matchParentSize()) {
                    Box(
                        Modifier.align(Alignment.TopEnd).size(48.dp)
                            .clickable(role = Role.Button, onClick = ::toggle),
                    ) {
                        TranscriptToggle(
                            expanded.value,
                            Modifier.align(Alignment.TopEnd).padding(end = if (timestamped) 8.dp else 4.dp),
                        )
                    }
                }
            }
            if (expanded.value) {
                val state = registry.result(key)
                val transcript = state.transcript
                Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    HorizontalDivider()
                    SelectionContainer {
                        Text(
                            text = transcript?.text?.takeIf(String::isNotEmpty) ?: stringResource(
                                state.failure ?: if (state.running) R.string.common_transcribing else R.string.screen_room_transcript_no_speech,
                            ),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            style = ElementTheme.typography.fontBodyMdRegular,
                        )
                    }
                }
            }
        },
    ) { children, constraints ->
        val media = children.first().measure(constraints)
        val text = children.getOrNull(1)?.measure(constraints.copy(minHeight = 0, maxWidth = media.width))
        layout(media.width, media.height + (text?.height ?: 0)) {
            media.placeRelative(0, 0)
            text?.placeRelative(0, media.height)
        }
    }
}

@Composable
private fun TranscriptToggle(expanded: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .offset(y = 2.dp)
            .size(24.dp)
            .clip(CircleShape)
            .background(ElementTheme.colors.bgCanvasDefault),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_audio_transcript),
            contentDescription = stringResource(if (expanded) R.string.action_collapse_transcript else R.string.action_show_transcript),
            modifier = Modifier.size(18.dp),
            tint = ElementTheme.colors.iconSecondary,
        )
        Icon(
            painter = painterResource(R.drawable.ic_transcript_chevron),
            contentDescription = null,
            modifier = Modifier.size(18.dp).graphicsLayer {
                // Rotate inside the speech bubble body, above its tail.
                transformOrigin = TransformOrigin(0.5f, 10.5f / 24f)
                rotationZ = if (expanded) 180f else 0f
            },
            tint = ElementTheme.colors.iconSecondary,
        )
    }
}

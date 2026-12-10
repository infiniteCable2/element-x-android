/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.messages.impl.speech

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.messages.impl.R
import io.element.android.features.messages.impl.timeline.model.event.TimelineItemEventContentWithAttachment
import io.element.android.libraries.designsystem.theme.components.HorizontalDivider
import io.element.android.libraries.designsystem.theme.components.Icon
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.ui.common.layout.ContentAvoidingLayoutData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

@Composable
internal fun TranscriptBubble(
    attachment: TimelineItemEventContentWithAttachment,
    enabled: Boolean,
    onContentLayoutChange: (ContentAvoidingLayoutData) -> Unit,
    player: @Composable () -> Unit,
) {
    val service = LocalAudioTranscriptService.current
    if (!enabled || service == null || Build.VERSION.SDK_INT < 33) {
        player()
        return
    }
    val context = LocalContext.current
    var expanded by remember(attachment) { mutableStateOf(false) }
    var transcript by remember(attachment) { mutableStateOf<String?>(null) }
    var failed by remember(attachment) { mutableStateOf(false) }
    LaunchedEffect(expanded, attachment) {
        if (expanded && transcript == null) {
            failed = false
            try {
                transcript = service.transcribe(context, attachment)
            } catch (_: TimeoutCancellationException) {
                failed = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            }
        }
    }
    Column(Modifier.onSizeChanged { onContentLayoutChange(ContentAvoidingLayoutData(contentWidth = it.width, contentHeight = it.height)) }) {
        Box {
            player()
            Box(
                modifier = Modifier.align(Alignment.TopEnd)
                    .size(24.dp)
                    .clickable(role = Role.Button) { expanded = !expanded },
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
                    modifier = Modifier.size(18.dp).rotate(if (expanded) 180f else 0f),
                    tint = ElementTheme.colors.iconSecondary,
                )
            }
        }
        if (expanded) {
            HorizontalDivider()
            SelectionContainer {
                Text(
                    text = transcript ?: stringResource(if (failed) R.string.error_local_transcript else R.string.common_transcribing),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    style = ElementTheme.typography.fontBodyMdRegular,
                )
            }
        }
    }
}

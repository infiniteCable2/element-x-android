/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.messages.impl.speech

import android.os.Build
import android.speech.SpeechRecognizer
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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

private val LocalBubbleTranscriptExpansion = compositionLocalOf<MutableState<Boolean>?> { null }

@Composable
internal fun TranscriptBubble(
    attachment: TranscriptMedia,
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
    val outerExpansion = LocalBubbleTranscriptExpansion.current
    val expansion: MutableState<Boolean> = outerExpansion ?: remember(attachment) { mutableStateOf(false) }
    val expanded = expansion.value
    var transcript by remember(attachment) { mutableStateOf<FileTranscript?>(null) }
    var failureMessage by remember(attachment) { mutableStateOf<Int?>(null) }
    LaunchedEffect(expanded, attachment) {
        if (expanded && (transcript?.complete != true || transcript?.text.isNullOrEmpty())) {
            failureMessage = null
            try {
                transcript = service.transcribe(context, attachment)
            } catch (_: TimeoutCancellationException) {
                failureMessage = R.string.screen_room_transcript_retry
            } catch (failure: TranscriptMediaFailure) {
                failureMessage = failure.messageRes
            } catch (failure: FileRecognitionFailure) {
                failureMessage = when (failure.code) {
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> R.string.screen_room_transcript_language
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> R.string.screen_room_transcript_busy
                    else -> R.string.screen_room_transcript_retry
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failureMessage = R.string.error_local_transcript
            }
        }
    }
    Column(Modifier.onSizeChanged { onContentLayoutChange(ContentAvoidingLayoutData(contentWidth = it.width, contentHeight = it.height)) }) {
        Box {
            player()
            if (outerExpansion == null) TranscriptToggle(expanded, { expansion.value = !expanded }, Modifier.align(Alignment.TopEnd))
        }
        if (expanded) {
            HorizontalDivider()
            SelectionContainer {
                Text(
                    text = transcript?.text?.takeIf(String::isNotEmpty) ?: stringResource(
                        failureMessage ?: if (transcript == null) R.string.common_transcribing else R.string.screen_room_transcript_no_speech,
                    ),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    style = ElementTheme.typography.fontBodyMdRegular,
                )
            }
        }
    }
}

/** The player's measured width can exclude the timestamp. Anchor to the complete bubble instead. */
@Composable
internal fun TimestampedTranscriptLayout(itemKey: Any, content: @Composable () -> Unit) {
    val expanded = remember(itemKey) { mutableStateOf(false) }
    Box {
        CompositionLocalProvider(LocalBubbleTranscriptExpansion provides expanded) { content() }
        TranscriptToggle(expanded.value, { expanded.value = !expanded.value }, Modifier.align(Alignment.TopEnd).padding(end = 8.dp))
    }
}

@Composable
private fun TranscriptToggle(expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .offset(y = 2.dp)
            .size(24.dp)
            .clip(CircleShape)
            .background(ElementTheme.colors.bgCanvasDefault)
            .clickable(role = Role.Button) { onToggle() },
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

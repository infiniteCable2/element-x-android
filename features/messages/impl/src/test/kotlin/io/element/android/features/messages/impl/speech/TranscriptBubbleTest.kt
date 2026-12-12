// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import io.element.android.features.messages.impl.R
import io.element.android.features.messages.impl.timeline.model.event.aTimelineItemVideoContent
import io.element.android.features.messages.impl.timeline.model.event.aTimelineItemAudioContent
import io.element.android.libraries.matrix.test.media.FakeMatrixMediaLoader
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranscriptBubbleTest : RobolectricTest() {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the transcript control uses the timestamp edge even for a shorter player`() = runAndroidComposeUiTest<ComponentActivity> {
        val show = requireNotNull(activity).getString(R.string.action_show_transcript)
        val hide = requireNotNull(activity).getString(R.string.action_collapse_transcript)
        val service = AudioTranscriptService(FakeMatrixMediaLoader(), requireNotNull(activity).lifecycleScope)
        val visible = androidx.compose.runtime.mutableStateOf(true)
        val media = aTimelineItemAudioContent()
        setContent {
            CompositionLocalProvider(LocalAudioTranscriptService provides service) {
                if (visible.value) TimestampedTranscriptLayout("synthetic event", media) {
                    Box(Modifier.size(280.dp, 80.dp)) {
                        TranscriptBubble(media, true, {}) { Text("Player") }
                        Text("14:12", Modifier.align(Alignment.BottomEnd).padding(end = 8.dp))
                    }
                }
            }
        }
        val toggle = onNodeWithContentDescription(show)
        val time = onNodeWithText("14:12").fetchSemanticsNode().boundsInRoot
        val player = onNodeWithText("Player").fetchSemanticsNode().boundsInRoot
        val hit = toggle.fetchSemanticsNode().boundsInRoot
        assertThat(hit.width).isWithin(1f).of(with(density) { 48.dp.toPx() })
        assertThat(hit.height).isWithin(1f).of(with(density) { 48.dp.toPx() })
        val icon = onNodeWithContentDescription(show, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertThat(icon.left).isGreaterThan(player.right)
        assertThat(icon.top - player.top).isWithin(0.5f).of(with(density) { 5.dp.roundToPx().toFloat() })
        assertThat(icon.right).isWithin(1f).of(time.right - with(density) { 3.dp.roundToPx() })
        assertThat(icon.bottom).isLessThan(time.top)
        // Hit the invisible part of the 48dp target, outside the 24dp circle.
        toggle.performTouchInput { click(center - androidx.compose.ui.geometry.Offset(19.dp.toPx(), 0f)) }
        onNodeWithContentDescription(hide).assertExists()
        runOnIdle { visible.value = false }
        onNodeWithContentDescription(hide).assertDoesNotExist()
        runOnIdle { visible.value = true }
        onNodeWithContentDescription(hide).assertExists()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the marked video can be opened and collapsed independently of playback`() = runAndroidComposeUiTest<ComponentActivity> {
        val service = AudioTranscriptService(FakeMatrixMediaLoader(), requireNotNull(activity).lifecycleScope)
        val content = aTimelineItemVideoContent().copy(isVideoNote = true)
        val show = requireNotNull(activity).getString(R.string.action_show_transcript)
        val hide = requireNotNull(activity).getString(R.string.action_collapse_transcript)
        setContent {
            CompositionLocalProvider(LocalAudioTranscriptService provides service) {
                TranscriptBubble(content, enabled = content.isVideoNote, onContentLayoutChange = {}) { Text("Video 0:08") }
            }
        }
        onNodeWithContentDescription(show).performClick()
        onNodeWithText("Video 0:08").assertExists()
        onNodeWithContentDescription(hide).performClick()
        onNodeWithContentDescription(show).assertExists()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `transcript toggle retains the audio player through expand and collapse`() = runAndroidComposeUiTest<ComponentActivity> {
        val service = AudioTranscriptService(FakeMatrixMediaLoader(), requireNotNull(activity).lifecycleScope)
        val attachment = aTimelineItemAudioContent()
        val show = requireNotNull(activity).getString(R.string.action_show_transcript)
        val hide = requireNotNull(activity).getString(R.string.action_collapse_transcript)
        setContent {
            CompositionLocalProvider(LocalAudioTranscriptService provides service) {
                TranscriptBubble(attachment, enabled = true, onContentLayoutChange = {}) { Text("00:42") }
            }
        }
        onNodeWithContentDescription(show).performClick()
        onNodeWithText("00:42").assertExists()
        onNodeWithContentDescription(hide).performClick()
        onNodeWithContentDescription(show).assertExists()
        onNodeWithText("00:42").assertExists()
    }
}

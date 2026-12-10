// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import io.element.android.features.messages.impl.R
import io.element.android.features.messages.impl.timeline.model.event.aTimelineItemVideoContent
import io.element.android.features.messages.impl.timeline.model.event.aTimelineItemAudioContent
import io.element.android.libraries.matrix.test.media.FakeMatrixMediaLoader
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test

class TranscriptBubbleTest : RobolectricTest() {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the marked video can be opened and collapsed independently of playback`() = runAndroidComposeUiTest<ComponentActivity> {
        val service = AudioTranscriptService(FakeMatrixMediaLoader())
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
        val service = AudioTranscriptService(FakeMatrixMediaLoader())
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

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import io.element.android.features.messages.impl.R
import io.element.android.features.messages.impl.timeline.aTimelineItemEvent
import io.element.android.features.messages.impl.timeline.components.ATimelineItemEventRow
import io.element.android.features.messages.impl.timeline.di.LocalTimelineItemPresenterFactories
import io.element.android.features.messages.impl.timeline.di.aFakeTimelineItemPresenterFactories
import io.element.android.features.messages.impl.timeline.model.event.TimelineItemEventContent
import io.element.android.features.messages.impl.timeline.model.event.aTimelineItemVideoContent
import io.element.android.features.messages.impl.timeline.model.event.aTimelineItemVoiceContent
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.matrix.test.media.FakeMatrixMediaLoader
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranscriptRowHeightTest : RobolectricTest() {
    @Test
    fun `closed transcript preserves the voice message row height`() =
        checkHeight(aTimelineItemVoiceContent(caption = null))

    @Test
    fun `closed transcript preserves the video note row height`() =
        checkHeight(aTimelineItemVideoContent().copy(isVideoNote = true))

    @OptIn(ExperimentalTestApi::class)
    private fun checkHeight(content: TimelineItemEventContent) = runAndroidComposeUiTest<ComponentActivity> {
        val event = aTimelineItemEvent(content = content)
        val enabled = mutableStateOf(false)
        val service = AudioTranscriptService(FakeMatrixMediaLoader(), requireNotNull(activity).lifecycleScope)
        val presenters = aFakeTimelineItemPresenterFactories()
        val show = requireNotNull(activity).getString(R.string.action_show_transcript)
        val hide = requireNotNull(activity).getString(R.string.action_collapse_transcript)
        setContent {
            ElementPreview {
                key(enabled.value) {
                    CompositionLocalProvider(
                        LocalTimelineItemPresenterFactories provides presenters,
                        LocalAudioTranscriptService provides service.takeIf { enabled.value },
                    ) {
                        Box(Modifier.width(320.dp).testTag("message row")) { ATimelineItemEventRow(event) }
                    }
                }
            }
        }
        fun height() = onNodeWithTag("message row").fetchSemanticsNode().size.height
        onNodeWithContentDescription(show).assertDoesNotExist()
        val originalHeight = height()
        runOnIdle { enabled.value = true }
        onNodeWithContentDescription(show).assertExists()
        assertThat(height()).isEqualTo(originalHeight)
        val before = onNodeWithContentDescription(show).fetchSemanticsNode().boundsInRoot
        onNodeWithContentDescription(show).performClick()
        val after = onNodeWithContentDescription(hide).fetchSemanticsNode().boundsInRoot
        assertThat(after).isEqualTo(before)
        assertThat(height()).isGreaterThan(originalHeight)
        onNodeWithContentDescription(hide).performClick()
        assertThat(height()).isEqualTo(originalHeight)
    }
}

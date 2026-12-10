// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import androidx.activity.ComponentActivity
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import io.element.android.features.messages.impl.R
import io.element.android.libraries.textcomposer.model.VoiceMessageRecorderEvent
import io.element.android.libraries.textcomposer.model.VoiceMessageState
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test

class CaptureModeGestureTest : RobolectricTest() {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `tap records and early upward swipe opens the mode picker without recording`() = runAndroidComposeUiTest<ComponentActivity> {
        val host = requireNotNull(activity)
        val voice = host.getString(R.string.common_capture_voice)
        val video = host.getString(R.string.common_capture_video)
        val events = mutableListOf<VoiceMessageRecorderEvent>()
        setContent {
            CaptureControls(
                state = remember { aMessageComposerState().copy(capturePreferenceKey = "gesture-test") },
                hasText = false,
                voice = VoiceMessageState.Idle,
                recording = null,
                video = remember { FrontVideoCapture(host) },
                clearVoice = {}, record = { events += it }, sendVoice = {}, send = {},
            )
        }
        onNodeWithContentDescription(voice).performTouchInput { click() }
        assertThat(events).containsExactly(VoiceMessageRecorderEvent.Start)
        onNodeWithContentDescription(voice).performTouchInput {
            down(center)
            moveTo(center - Offset(0f, 30.dp.toPx()), delayMillis = 60)
            up()
        }
        onNodeWithText(video).performClick()
        onNodeWithContentDescription(video).assertExists()
        assertThat(events).containsExactly(VoiceMessageRecorderEvent.Start)
    }
}

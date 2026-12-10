// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import io.element.android.features.messages.api.timeline.voicemessages.composer.aVoiceMessageComposerState
import io.element.android.features.messages.impl.R
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.textcomposer.model.aTextEditorStateMarkdown
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test
import org.robolectric.annotation.GraphicsMode
import java.io.File

@OptIn(ExperimentalTestApi::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CaptureDraftGalleryTest : RobolectricTest() {
    @Test
    fun `room composer exposes separate preview and remove actions for each draft tile`() = runAndroidComposeUiTest<ComponentActivity> {
        val host = requireNotNull(activity)
        val events = mutableListOf<MessageComposerEvent>()
        val voice = host.getString(R.string.common_capture_voice)
        val remove = host.getString(R.string.capture_remove_part, 2, voice)
        setContent {
            ElementPreview {
                val parts = remember {
                    listOf(
                        CapturePart("document", mime = "application/pdf", displayName = "Wanderkarte.pdf"),
                        CapturePart("voice", mime = "audio/mp4", voice = true, durationMs = 12000, waveform = listOf(0.3f, 0.8f, 0.5f)),
                    )
                }
                MessageComposerView(
                    modifier = Modifier.width(360.dp).height(IntrinsicSize.Min).testTag("room-composer"),
                    state = aMessageComposerState(
                        textEditorState = aTextEditorStateMarkdown(initialText = "Nova, welche Route würdest du empfehlen?"),
                        eventSink = events::add,
                    ).copy(captureParts = parts, capturePreferenceKey = "gallery-ui-test"),
                    voiceMessageState = aVoiceMessageComposerState(),
                )
            }
        }
        onNodeWithContentDescription("Wanderkarte.pdf").performClick()
        onNodeWithContentDescription(remove).performClick()
        assertThat(events.filterIsInstance<MessageComposerEvent.OpenDraftMedia>()).containsExactly(MessageComposerEvent.OpenDraftMedia("document"))
        assertThat(events.filterIsInstance<MessageComposerEvent.RemoveCapture>()).containsExactly(MessageComposerEvent.RemoveCapture("voice"))
        val image = onNodeWithTag("room-composer").captureToImage().asAndroidBitmap()
        val output = File("build/reports/composer/draft-gallery.png")
        output.parentFile.mkdirs()
        output.outputStream().use { assertThat(image.compress(Bitmap.CompressFormat.PNG, 100, it)).isTrue() }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions.TextOnStart
import org.junit.Test

class AssistantOverlayPanelsTest {
    @Test
    fun `open text survives collapsing and reopening the controls`() {
        val start = AssistantOverlayPanels.start(AssistantOverlayOptions())
        assertThat(start.controlsOpen).isTrue()
        assertThat(start.textOpen).isTrue()
        val dot = start.closeControls()
        assertThat(dot.controlsOpen).isFalse()
        assertThat(dot.textOpen).isTrue()
        assertThat(dot.toggleControls()).isEqualTo(start)
    }

    @Test
    fun `dot only can show text on its own or wait for controls the first time`() {
        val options = AssistantOverlayOptions(openControlsOnStart = false)
        val alongside = AssistantOverlayPanels.start(options.copy(textOnStart = TextOnStart.AlongsideDot))
        assertThat(alongside.controlsOpen).isFalse()
        assertThat(alongside.textOpen).isTrue()

        val withControls = AssistantOverlayPanels.start(options)
        assertThat(withControls.textOpen).isFalse()
        val opened = withControls.toggleControls()
        assertThat(opened.textOpen).isTrue()
        assertThat(opened.toggleText().closeControls().toggleControls().textOpen).isFalse()
    }

    @Test
    fun `text off at startup can still be opened independently`() {
        val start = AssistantOverlayPanels.start(AssistantOverlayOptions(textOnStart = TextOnStart.Off))
        assertThat(start.controlsOpen).isTrue()
        assertThat(start.textOpen).isFalse()
        assertThat(start.toggleText().textOpen).isTrue()
    }

    @Test
    fun `drag reaches either edge and stays in bounds across screen sizes`() {
        val position = AssistantDotPosition()
        val travel = IntOffset(200, 500)
        assertThat(position.offset(travel)).isEqualTo(IntOffset(200, 430))
        position.beginDrag()
        position.drag(Offset(-70f, -20f), travel)
        assertThat(position.offset(travel)).isEqualTo(IntOffset(130, 410))
        position.drag(Offset(-300f, -1000f), travel)
        assertThat(position.offset(travel)).isEqualTo(IntOffset.Zero)
        position.drag(Offset(-250f, -490f), travel)
        assertThat(position.offset(travel)).isEqualTo(IntOffset.Zero)
        position.beginDrag()
        position.drag(Offset(300f, 250f), travel)
        assertThat(position.offset(IntOffset(300, 300))).isEqualTo(IntOffset(300, 150))
    }
}

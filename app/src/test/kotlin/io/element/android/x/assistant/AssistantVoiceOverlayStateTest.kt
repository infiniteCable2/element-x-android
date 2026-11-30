/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.callnative.impl.AssistantVoiceCaption
import org.junit.Test

class AssistantVoiceOverlayStateTest {
    @Test
    fun `ending a call dismisses the session rather than showing the old call panel`() {
        val live = AssistantVoiceOverlayState.Presentation(
            attemptId = "call",
            voice = AssistantVoiceState(AssistantVoicePhase.Connected),
            panels = AssistantOverlayPanels(controlsOpen = true, textOpen = true),
        )
        assertThat(live.surface(lockscreen = false)).isEqualTo(AssistantOverlaySurface.Dot)
        assertThat(live.surface(lockscreen = true)).isEqualTo(AssistantOverlaySurface.LockscreenPanel)
        assertThat(live.copy(panels = null).surface(lockscreen = false)).isEqualTo(AssistantOverlaySurface.Preparing)

        val ended = live.copy(voice = AssistantVoiceState(AssistantVoicePhase.Ended))
        assertThat(ended.surface(lockscreen = false)).isEqualTo(AssistantOverlaySurface.Hidden)
        assertThat(ended.surface(lockscreen = true)).isEqualTo(AssistantOverlaySurface.Hidden)
        assertThat(ended.copy(panels = null).surface(lockscreen = false)).isEqualTo(AssistantOverlaySurface.Hidden)
        assertThat(live.copy(voice = AssistantVoiceState(AssistantVoicePhase.Failed)).surface(lockscreen = false))
            .isEqualTo(AssistantOverlaySurface.StatusCard)
        assertThat(live.copy(voice = AssistantVoiceState(AssistantVoicePhase.NoSpeech)).surface(lockscreen = false))
            .isEqualTo(AssistantOverlaySurface.StatusCard)
    }

    @Test
    fun `a quick redial starts connecting immediately and discards late state and captions from the previous attempt`() {
        val overlay = AssistantVoiceOverlayState()
        val caption = AssistantVoiceCaption(1, AssistantVoiceCaption.Role.User, "Sample request")
        overlay.begin("previous")
        overlay.update("previous") {
            it.copy(voice = AssistantVoiceState(AssistantVoicePhase.Ended, assistantName = "Avery"), captions = listOf(caption))
        }

        overlay.begin("current")
        overlay.update("previous") { error("Stale events must not update the current presentation") }
        assertThat(overlay.presentation.value).isEqualTo(AssistantVoiceOverlayState.Presentation("current"))

        overlay.update("current") { it.copy(voice = AssistantVoiceState(AssistantVoicePhase.Failed)) }
        assertThat(overlay.presentation.value.voice.phase).isEqualTo(AssistantVoicePhase.Failed)

        overlay.begin("retry")
        assertThat(overlay.presentation.value).isEqualTo(AssistantVoiceOverlayState.Presentation("retry"))
    }
}

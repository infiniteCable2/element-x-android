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

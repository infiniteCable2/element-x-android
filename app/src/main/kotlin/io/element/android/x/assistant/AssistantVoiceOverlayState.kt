/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import io.element.android.features.callnative.impl.AssistantVoiceCaption
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal class AssistantVoiceOverlayState {
    data class Presentation(
        val attemptId: String? = null,
        val voice: AssistantVoiceState = AssistantVoiceState(),
        val captions: List<AssistantVoiceCaption> = emptyList(),
        val spokenCaptionSequence: Long? = null,
        val toolboxReadOnly: Boolean = false,
        val sessionId: SessionId? = null,
        val roomId: RoomId? = null,
        val panels: AssistantOverlayPanels? = null,
    )

    private val mutablePresentation = MutableStateFlow(Presentation())
    val presentation = mutablePresentation.asStateFlow()

    fun begin(attemptId: String) {
        mutablePresentation.value = Presentation(attemptId)
    }

    fun update(attemptId: String, transform: (Presentation) -> Presentation) {
        mutablePresentation.update { if (it.attemptId == attemptId) transform(it) else it }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.preferences.api.store

data class AssistantVoiceOptions(
    val fontPercent: Int = 100,
    val speechTimeoutSeconds: Int = 0,
    val overlay: AssistantOverlayOptions = AssistantOverlayOptions(),
) {
    fun normalised() = copy(
        fontPercent = fontPercent.coerceIn(fontSizes),
        speechTimeoutSeconds = speechTimeoutSeconds.takeIf { it in speechTimeouts } ?: 0,
    )

    companion object {
        val fontSizes = 90..140
        val speechTimeouts = listOf(0, 6, 10, 15, 30)
    }
}

data class AssistantOverlayOptions(
    val showIdleDot: Boolean = false,
    val openControlsOnStart: Boolean = true,
    val textOnStart: TextOnStart = TextOnStart.WithControls,
    val orientation: Orientation = Orientation.Horizontal,
    val tap: Action = Action.Conversation,
    val hold: Action = Action.Chat,
) {
    enum class Action { Conversation, Chat, None }
    enum class TextOnStart { Off, WithControls, AlongsideDot }
    enum class Orientation { Horizontal, Vertical }
}

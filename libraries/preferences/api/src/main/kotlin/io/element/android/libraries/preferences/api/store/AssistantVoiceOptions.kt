/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.preferences.api.store

data class AssistantVoiceOptions(val fontPercent: Int = 100, val speechTimeoutSeconds: Int = 0) {
    fun normalised() = copy(
        fontPercent = fontPercent.coerceIn(fontSizes),
        speechTimeoutSeconds = speechTimeoutSeconds.takeIf { it in speechTimeouts } ?: 0,
    )

    companion object {
        val fontSizes = 90..140
        val speechTimeouts = listOf(0, 6, 10, 15, 30)
    }
}

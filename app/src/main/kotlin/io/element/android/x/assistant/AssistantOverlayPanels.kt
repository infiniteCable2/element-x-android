/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions.TextOnStart

internal data class AssistantOverlayPanels(
    val controlsOpen: Boolean,
    val textOpen: Boolean,
    private val openTextWithFirstControls: Boolean = false,
) {
    fun toggleControls(): AssistantOverlayPanels =
        if (controlsOpen) closeControls() else copy(
            controlsOpen = true,
            textOpen = textOpen || openTextWithFirstControls,
            openTextWithFirstControls = false,
        )

    fun closeControls(): AssistantOverlayPanels = copy(controlsOpen = false)

    fun toggleText(): AssistantOverlayPanels = copy(textOpen = !textOpen, openTextWithFirstControls = false)

    companion object {
        fun start(options: AssistantOverlayOptions) = AssistantOverlayPanels(
            controlsOpen = options.openControlsOnStart,
            textOpen = options.textOnStart == TextOnStart.AlongsideDot ||
                (options.textOnStart == TextOnStart.WithControls && options.openControlsOnStart),
            openTextWithFirstControls = options.textOnStart == TextOnStart.WithControls && !options.openControlsOnStart,
        )
    }
}

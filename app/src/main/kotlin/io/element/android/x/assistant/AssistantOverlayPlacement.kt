/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

internal class AssistantOverlayPosition {
    private var lift by mutableStateOf(0.dp)

    fun reset() {
        lift = 0.dp
    }

    fun displayed(upperLimit: Dp): Dp = lift.coerceIn(0.dp, upperLimit)

    fun move(delta: Dp, upperLimit: Dp): Boolean {
        val current = displayed(upperLimit)
        val next = (current + delta).coerceIn(0.dp, upperLimit)
        if (next == current) return false
        lift = next
        return true
    }
}

@Composable
internal fun AssistantOverlayPlacement(
    position: AssistantOverlayPosition,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier, Dp, (Dp) -> Boolean) -> Unit,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.BottomCenter) {
        val density = LocalDensity.current
        var panelHeight by remember { mutableStateOf(0.dp) }
        val upperLimit = (maxHeight - panelHeight).coerceAtLeast(0.dp)
        val panelModifier = Modifier
            .offset { IntOffset(0, -position.displayed(upperLimit).roundToPx()) }
            .onSizeChanged { panelHeight = with(density) { it.height.toDp() } }
        content(panelModifier, (maxHeight * 0.8f - 120.dp).coerceIn(0.dp, 520.dp)) { delta ->
            position.move(delta, upperLimit)
        }
    }
}

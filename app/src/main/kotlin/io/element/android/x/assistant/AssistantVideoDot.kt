// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import io.element.android.call.ui.video.CallVideoRenderer

@Composable
internal fun AssistantVideoDot(controller: AssistantVoiceController, attempt: String, memberId: String?) {
    val visible by controller.windowVisible.collectAsState()
    var size by remember { mutableStateOf(IntSize.Zero) }
    DisposableEffect(attempt) {
        onDispose { controller.avatarLayout(attempt, 0, 0) }
    }
    LaunchedEffect(attempt, size, visible) {
        if (!visible) controller.avatarLayout(attempt, 0, 0)
        else if (size.width > 0 && size.height > 0) controller.avatarLayout(attempt, size.width, size.height)
    }
    Box(Modifier.fillMaxSize().onSizeChanged { size = it }) {
        if (visible && memberId != null) {
            val frames = remember(attempt, memberId) { controller.avatarFrames(attempt, memberId) }
            if (frames != null) {
                var ready by remember(frames) { mutableStateOf(false) }
                CallVideoRenderer(
                    frames = frames,
                    isMirrored = false,
                    modifier = Modifier.fillMaxSize().alpha(if (ready) 1f else 0f),
                    fit = 0f,
                    onVideoSizeChange = { ready = true },
                )
            }
        }
    }
}

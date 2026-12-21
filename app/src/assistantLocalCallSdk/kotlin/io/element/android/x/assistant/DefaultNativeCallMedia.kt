/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.call.api.ElementCallController
import io.element.android.call.api.ElementCallData
import io.element.android.call.ui.LocalRemoteTileObserver
import io.element.android.call.ui.RemoteTileObserver
import io.element.android.features.callnative.impl.NativeCallMedia

@ContributesBinding(AppScope::class)
class DefaultNativeCallMedia : NativeCallMedia {
    override suspend fun awaitRelease(controller: ElementCallController) = controller.awaitAssistantAudioRelease()

    override val reportsTiles = true

    override suspend fun start(controller: ElementCallController, data: ElementCallData) = controller.startIfIdle(data)

    @Composable
    override fun ObserveTiles(onLayout: (String, Int, Int) -> Unit, content: @Composable () -> Unit) {
        val latest = rememberUpdatedState(onLayout)
        val observer = remember { RemoteTileObserver { id, width, height -> latest.value(id, width, height) } }
        CompositionLocalProvider(LocalRemoteTileObserver provides observer, content = content)
    }
}

internal fun ElementCallData.withHostReadyTone(): ElementCallData = copy(playJoinSound = false)

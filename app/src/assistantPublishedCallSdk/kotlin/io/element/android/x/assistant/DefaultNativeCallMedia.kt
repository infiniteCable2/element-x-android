/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import androidx.compose.runtime.Composable
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.call.api.ElementCallController
import io.element.android.call.api.ElementCallData
import io.element.android.features.callnative.impl.NativeCallMedia
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

@ContributesBinding(AppScope::class)
class DefaultNativeCallMedia : NativeCallMedia {
    override suspend fun awaitRelease(controller: ElementCallController) = controller.awaitAssistantAudioRelease()

    override val reportsTiles = false

    override suspend fun start(controller: ElementCallController, data: ElementCallData): Boolean {
        if (controller.state.value != null) return false
        controller.startCall(data)
        return withTimeoutOrNull(8_000) { controller.state.first { it?.callData === data } } != null
    }

    @Composable
    override fun ObserveTiles(onLayout: (String, Int, Int) -> Unit, content: @Composable () -> Unit) = content()
}

internal fun ElementCallData.withHostReadyTone(): ElementCallData = this

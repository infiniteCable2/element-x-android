// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.core.RoomId

fun interface AssistantHomeContent {
    @Composable
    fun Render(
        client: MatrixClient,
        list: LazyListState,
        add: () -> Unit,
        openSettings: () -> Unit,
        conversation: @Composable (io.element.android.libraries.matrix.api.roomlist.RoomSummary, Boolean) -> Unit,
    )
}

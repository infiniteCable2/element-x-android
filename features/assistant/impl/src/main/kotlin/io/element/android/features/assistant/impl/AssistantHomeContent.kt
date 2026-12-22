// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.roomlist.RoomSummary

fun interface AssistantHomeContent {
    @Composable
    fun Render(
        client: MatrixClient,
        list: LazyListState,
        add: () -> Unit,
        openSettings: () -> Unit,
        openWork: (io.element.android.libraries.matrix.api.core.RoomId?, String?) -> Unit,
        conversation: @Composable (RoomSummary, Boolean, String?) -> Unit,
    )
}

fun interface AssistantActivityLabel {
    @Composable
    fun title(
        account: io.element.android.libraries.matrix.api.core.SessionId,
        room: io.element.android.libraries.matrix.api.core.RoomId,
    ): String?
}

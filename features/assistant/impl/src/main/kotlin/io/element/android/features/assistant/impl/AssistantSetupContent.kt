// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.compose.runtime.Composable
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.core.RoomId

interface AssistantSetupContent {
    @Composable
    fun Connect(client: MatrixClient, room: RoomId?, close: () -> Unit, open: (RoomId) -> Unit)

    @Composable
    fun MainPreference(client: MatrixClient)
}

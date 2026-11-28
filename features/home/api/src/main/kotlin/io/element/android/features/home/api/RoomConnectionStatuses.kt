/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.home.api

import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.flow.Flow

data class RoomConnectionStatus(
    val node: Connection? = null,
    val assistant: Connection? = null,
) {
    enum class Connection { Connected, Connecting, Disconnected, NoConversation }
}

fun interface RoomConnectionStatuses {
    fun observe(sessionId: SessionId): Flow<Map<RoomId, RoomConnectionStatus>>
}

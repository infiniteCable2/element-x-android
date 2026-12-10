// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.libraries.preferences.api.store

import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId

fun interface OrderedInputSupport {
    enum class Route { OrdinaryChat, VerifiedAssistant, Unavailable }
    suspend fun forRoom(account: SessionId, room: RoomId): Route
}

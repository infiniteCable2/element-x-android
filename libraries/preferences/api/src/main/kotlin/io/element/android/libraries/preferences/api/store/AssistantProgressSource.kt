// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.libraries.preferences.api.store

import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.flow.Flow

/** Collected only for the lifetime of a visible, encrypted conversation. Null revokes a route. */
fun interface AssistantProgressSource {
    fun observe(account: SessionId, room: RoomId): Flow<AssistantProgressRoute?>
}

class AssistantProgressRoute(
    val chat: AssistantChat,
    val snapshots: Flow<ProgressEnvelope>,
)

class ProgressEnvelope(val subscription: String, val json: String)

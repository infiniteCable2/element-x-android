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
    val stop: suspend (ProgressStop) -> Boolean = { false },
)

class ProgressStop(
    val subscription: String,
    val request: String,
    val turn: String,
    val thread: String?,
    val cancelId: String,
)

class ProgressEnvelope(
    val subscription: String,
    val json: String,
    val receivedAt: Long? = null,
    val version: Int = 1,
    val disconnected: Boolean = false,
)

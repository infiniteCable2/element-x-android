// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.libraries.preferences.api.store

import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.flow.Flow

/** Single activity contract for encrypted device messages and room summaries. */
object AssistantProgressWire {
    const val TYPE = "io.openclaw.progress"
    const val VERSION = 1
    const val CAPABILITY = "progress"
}

/** Collected only for the lifetime of a visible, encrypted conversation. Null revokes a route. */
fun interface AssistantProgressSource {
    fun observe(account: SessionId, room: RoomId): Flow<AssistantProgressRoute?>
}

open class AssistantProgressRoute(
    val chat: AssistantChat,
    val snapshots: Flow<ProgressEnvelope>,
    val details: suspend (ProgressQuery) -> ProgressReply? = { null },
    val stop: suspend (ProgressStop) -> Boolean = { false },
)

class ProgressStop(
    val subscription: String,
    val request: String,
    val turn: String,
    val thread: String?,
    val cancelId: String,
)

class ProgressQuery(
    val request: String,
    val turn: String,
    val thread: String?,
    val phase: Long,
    val step: String,
    val nonce: String,
    val offset: Int,
)

class ProgressReply(val subscription: String, val json: String)

class ProgressEnvelope(
    val subscription: String,
    val json: String,
    val receivedAt: Long? = null,
    val disconnected: Boolean = false,
)

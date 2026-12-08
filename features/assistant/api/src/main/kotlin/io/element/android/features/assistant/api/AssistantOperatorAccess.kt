/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.api

import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId

data class OperatorTarget(val account: SessionId, val room: RoomId, val peer: UserId, val device: DeviceId)

data class OperatorPublicIdentity(val fingerprint: String, val publicKey: String)

class PairingUpgradeRejected : Exception()

class OperatorConfirmationRequired : Exception()

class OperatorBootstrapInvalid : Exception()

/** Short-lived connections. The caller retains its target across review, confirmation and readback. */
interface AssistantOperatorAccess {
    suspend fun currentTarget(account: SessionId): OperatorTarget?
    suspend fun isPaired(target: OperatorTarget): Boolean
    suspend fun publicIdentity(target: OperatorTarget): OperatorPublicIdentity
    suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean = false)
    suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T
}

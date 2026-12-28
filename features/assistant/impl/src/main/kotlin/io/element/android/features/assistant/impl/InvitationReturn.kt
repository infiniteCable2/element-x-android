/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.os.SystemClock
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.SessionId

/** Only a joined, encrypted direct chat with a pinned first identity may request this handoff. */
class InvitationVerificationRequired(val target: OperatorTarget, val localDevice: DeviceId) : IllegalStateException()

/** One short-lived address, never a credential, decision or queued command. No disk or saved state. */
class InvitationReturn(private val now: () -> Long = SystemClock::elapsedRealtime) {
    internal class Draft(
        val address: InvitationAddress,
        val target: OperatorTarget,
        val localDevice: DeviceId,
        val created: Long,
        val waitingForJoin: Boolean,
    )

    private var draft: Draft? = null

    @Synchronized
    internal fun hasDraft(): Boolean = draft != null

    @Synchronized
    internal fun remember(address: InvitationAddress, verification: InvitationVerificationRequired) {
        check(address.peer == verification.target.peer && address.device == verification.target.device)
        draft = Draft(address, verification.target, verification.localDevice, now(), waitingForJoin = false)
    }

    @Synchronized
    internal fun waiting(address: InvitationAddress, target: OperatorTarget, localDevice: DeviceId): Draft {
        check(address.peer == target.peer && address.device == target.device)
        return Draft(address, target, localDevice, now(), waitingForJoin = true).also { draft = it }
    }

    @Synchronized
    internal fun forget(expected: Draft?) {
        if (draft === expected) draft = null
    }

    @Synchronized
    internal fun take(account: SessionId, device: DeviceId): Draft? {
        val current = draft ?: return null
        draft = null
        return current.takeIf {
            it.target.account == account && it.localDevice == device &&
                now() - it.created in 0L until 600_000L
        }
    }
}

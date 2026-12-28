/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import kotlinx.coroutines.withTimeout
import java.util.UUID

/** An address, not a credential. Never resolve a URL or accept a profile or privilege in an invitation. */
internal data class InvitationAddress(val id: String, val peer: UserId, val device: DeviceId) {
    fun encode(): String = "$id ${peer.value} ${device.value}"

    companion object {
        fun forPending(row: EnrollmentRow, gatewayAccount: String?, target: OperatorTarget): InvitationAddress? {
            if (row.applicant != null || row.account != gatewayAccount) return null
            val address = InvitationAddress(row.id, target.peer, target.device)
            return runCatching { read(address.encode()) }.getOrNull()
        }

        fun read(value: String): InvitationAddress {
            require(value.length in 1..1024)
            val fields = value.trim().split(' ')
            require(fields.size == 3)
            val (id, peer, device) = fields
            val uuid = UUID.fromString(id)
            require(uuid.toString() == id && uuid.version() == 4 && uuid.variant() == 2)
            require(peer.matches(Regex("@[!-~]{1,255}:[!-~]{1,255}")))
            require(device != "*" && device.matches(Regex("[!-~]{1,255}")))
            return InvitationAddress(id, UserId(peer), DeviceId(device))
        }
    }
}

class InvitationChatMissing : IllegalStateException()
internal class EnrollmentEnded(val receipt: PersonalReceipt) : IllegalStateException()

/** Expected properties of an existing device login. Never used as proof of approval. */
internal data class PersonalLogin(val fingerprint: String, val granted: List<String>)

internal fun PersonalReceipt.approvedLogin(): PersonalLogin {
    check(outcome == EnrollmentOutcome.Approved)
    return PersonalLogin(fingerprint, granted)
}

internal sealed interface InvitationConnectionResult {
    data object DeviceConnected : InvitationConnectionResult
}

internal data class ChatAccess(val target: OperatorTarget, val login: PersonalLogin, val agentId: String) : InvitationConnectionResult

/** A temporary route may finish an approved login. It cannot change the selected assistant. */
class EnrollmentLink(
    internal val target: OperatorTarget,
    private val registerChat: (suspend (String) -> Unit)? = null,
    private val open: suspend () -> MatrixOperatorConnection,
) {
    internal suspend fun inspect(id: String) = open().inspectInvitation(id)
    internal suspend fun apply(offer: PersonalOffer) = open().applyForAccess(offer)
    internal suspend fun status(id: String) = open().checkApplication(id)

    internal suspend fun savedAccess(approval: PersonalReceipt? = null): ChatAccess {
        val access = open().savedChatAccess(approval?.approvedLogin())
        check(access.target == target && (approval == null || access.agentId == approval.agentId))
        return access
    }

    internal suspend fun register(access: ChatAccess) {
        check(target == access.target)
        check(open().personalAgent(access.login) == access.agentId)
        checkNotNull(registerChat)(access.agentId)
    }

    internal suspend fun finish(id: String, approval: PersonalReceipt) {
        check(approval.outcome == EnrollmentOutcome.Approved)
        val current = status(id).checkedAfter(approval)
        if (current.ended) throw EnrollmentEnded(current)
        // Keep the setup secret inside the transport. Never put it in Compose or saved state.
        val setup = open().collectSetup(id, approval)
        if (setup != null) open().loginAfterApproval(approval, setup)
        open().loginAfterApproval(approval, null)
    }
}

internal class EnrollmentClient(private val links: VerifiedOperatorLinks, private val account: SessionId) {
    class Preview(val address: InvitationAddress, val target: OperatorTarget, val offer: PersonalOffer)

    private var boundRoom: Pair<InvitationAddress, RoomId>? = null

    private var waiting: InvitationReturn.Draft? = null

    fun forgetWaiting() {
        links.invitationReturn.forget(waiting)
        waiting = null
    }

    suspend fun resume(): InvitationReturn.Draft? {
        if (!links.invitationReturn.hasDraft()) return null
        val draft = links.invitationReturn.take(account, links.invitationDevice(account)) ?: return null
        boundRoom = draft.address to draft.target.room
        return draft
    }

    private fun checkTarget(address: InvitationAddress, target: OperatorTarget) {
        check(target.account == account && target.peer == address.peer && target.device == address.device)
        boundRoom?.takeIf { it.first == address }?.let { check(it.second == target.room) }
    }

    suspend fun forVerification(address: InvitationAddress, expected: OperatorTarget): OperatorTarget = withTimeout(30_000L) {
        try {
            resolve(address)
        } catch (required: InvitationVerificationRequired) {
            check(required.target == expected && links.invitationDevice(account) == required.localDevice)
            links.invitationReturn.remember(address, required)
            return@withTimeout required.target
        }
        error("Verification no longer required")
    }

    private suspend fun resolve(address: InvitationAddress): EnrollmentLink {
        check(address.peer != account)
        val link = try {
            links.enrollment(account, address.peer, address.device, boundRoom?.takeIf { it.first == address }?.second)
        } catch (required: InvitationVerificationRequired) {
            checkTarget(address, required.target)
            forgetWaiting()
            boundRoom = address to required.target.room
            throw required
        } catch (missing: InvitationChatMissing) {
            check(boundRoom?.first != address)
            throw missing
        }
        checkTarget(address, link.target)
        forgetWaiting()
        boundRoom = address to link.target.room
        return link
    }

    suspend fun createChat(address: InvitationAddress): RoomId = withTimeout(30_000L) {
        check(address.peer != account)
        val device = links.invitationDevice(account)
        val room = links.createInvitationChat(account, address.peer, device)
        boundRoom = address to room
        val target = OperatorTarget(account, room, address.peer, address.device)
        waiting = links.invitationReturn.waiting(address, target, device)
        room
    }

    suspend fun inspect(address: InvitationAddress) = withTimeout(30_000L) {
        val link = resolve(address)
        Preview(address, link.target, link.inspect(address.id))
    }

    suspend fun submit(review: Preview) = withTimeout(30_000L) {
        val link = resolve(review.address)
        check(link.target == review.target && review.address.id == review.offer.invitation)
        link.apply(review.offer)
    }

    suspend fun finish(address: InvitationAddress, approval: PersonalReceipt): InvitationConnectionResult = withTimeout(90_000L) {
        check(approval.operatorSetup == (approval.agentId == null))
        val link = resolve(address)
        link.finish(address.id, approval)
        if (approval.operatorSetup) {
            InvitationConnectionResult.DeviceConnected
        } else {
            ChatAccess(link.target, approval.approvedLogin(), checkNotNull(approval.agentId))
        }
    }

    // Only the peer address is needed. An expired invitation is never reopened.
    suspend fun savedAccess(address: InvitationAddress, approval: PersonalReceipt? = null) = withTimeout(40_000L) {
        resolve(address).savedAccess(approval)
    }

    suspend fun registerChat(address: InvitationAddress, access: ChatAccess) = withTimeout(40_000L) {
        resolve(address).register(access)
    }

    suspend fun status(address: InvitationAddress) = withTimeout(30_000L) {
        resolve(address).status(address.id)
    }
}

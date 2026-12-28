// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

// The homeserver binds the ticket to the grant and the exact set of logins on this device.
// Keep only that match, never a copy of the account directory or a persisted navigation argument.
internal class LogoutProposal private constructor(
    private val account: String,
    private val login: String,
    val access: EnrolAccess,
    val peer: VerifiedMatrixDevice,
    private val ticket: String,
    val deadline: Long,
) {
    companion object {
        fun from(box: EnrolInbox, peer: VerifiedMatrixDevice, now: Long): LogoutProposal? {
            val ticket = box.logoutDevices[peer.user]?.get(peer.device) ?: return null
            if (box.reviewer || box.creator != box.account || box.device != box.loginDevice || box.expires <= now) return null
            if (box.lockActions[peer.user] != EnrolPurpose.Unlock || box.busy(peer.user)) return null
            return LogoutProposal(
                box.account, box.loginDevice, EnrolAccess(box.grant, box.expires), peer, ticket,
                minOf(box.expires, now + GATEWAY_SNAPSHOT_MS),
            )
        }
    }

    fun request(box: EnrolInbox, now: Long): EnrolCommand? {
        if (deadline <= now || account != box.account || login != box.loginDevice || access.grant != box.grant) return null
        if (from(box, peer, now)?.ticket != ticket) return null
        return EnrolCommand(box, EnrolAction.Logout, name = peer.user, targetDevice = peer.device)
    }
}

// Read before identification so a device replaced during or after the check cannot inherit a suggestion.
internal suspend fun MatrixAccounts.logoutSnapshot(account: SessionId): EnrolInbox? {
    if (!enabled) return null
    return try {
        withTimeoutOrNull(2_000L) { enrolments?.inbox(account) }?.takeIf { it.account == account.value && !it.reviewer }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Loss of Matrix access must not prevent the operator from revoking an OpenClaw device.
        null
    }
}

@Composable
internal fun LogoutProposalFields(proposal: LogoutProposal, box: EnrolInbox, submit: (EnrolCommand) -> Unit) {
    var expired by remember(proposal, box) { mutableStateOf(false) }
    LaunchedEffect(proposal, box) {
        delay(minOf(proposal.deadline, box.expires) - SystemClock.elapsedRealtime())
        expired = true
    }
    if (expired || proposal.request(box, SystemClock.elapsedRealtime()) == null) {
        Text(stringResource(R.string.login_proposal_stale))
        return
    }
    Text(stringResource(R.string.screen_logins_done))
    Text(proposal.peer.user)
    Text(stringResource(R.string.screen_logout_device, proposal.peer.device))
    Text(stringResource(R.string.screen_logout_effect))
    TextButton(onClick = {
        val request = proposal.request(box, SystemClock.elapsedRealtime())
        if (request == null) expired = true else submit(request)
    }) {
        Text(stringResource(R.string.screen_logout_request, proposal.peer.device))
    }
}

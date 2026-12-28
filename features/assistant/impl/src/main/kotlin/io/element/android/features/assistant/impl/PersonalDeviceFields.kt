/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import java.text.DateFormat
import java.util.Date

@Composable
internal fun RevocationCheckFields(check: () -> Unit, dismiss: () -> Unit) {
    Text(stringResource(R.string.login_revoke_read_only))
    Button(onClick = check) { Text(stringResource(R.string.login_revoke_check)) }
    TextButton(onClick = dismiss) { Text(stringResource(R.string.screen_accounts_close)) }
}

@PreviewsDayNight
@Composable
private fun RevocationCheckPreview() {
    ElementPreview {
        Column {
            Text(stringResource(R.string.login_revoke_unknown))
            RevocationCheckFields({}, {})
        }
    }
}

@Composable
internal fun PersonalDeviceFields(review: DeviceReview) {
    var selected by remember(review) { mutableStateOf<DeviceDecision?>(null) }
    val hint = when {
        review.requestsOnly -> R.string.pairing_requests_hint
        review.scoped -> R.string.profile_logins_hint
        else -> R.string.screen_logins_hint
    }
    Text(stringResource(hint))
    for (row in review.rows) {
        HorizontalDivider()
        DeviceDetails(row)
        if (!review.requestsOnly && row.activated) {
            val result = review.comparison?.takeIf { it.row === row }
            DeviceComparisonFields(result)
            TextButton(onClick = { review.compare(row) }, enabled = review.comparison?.checking != true) {
                Text(stringResource(R.string.login_device_compare))
            }
        }
        if (review.comparison?.checking == true) continue
        if (row.pairingRequestedUntil != null) {
            TextButton(onClick = { selected = DeviceDecision(row, DeviceAction.AllowPairing) }) {
                Text(stringResource(R.string.pairing_allow))
            }
            TextButton(onClick = { selected = DeviceDecision(row, DeviceAction.DenyPairing) }) {
                Text(stringResource(R.string.pairing_deny))
            }
        }
        if (row.confirmAgentId != null) {
            TextButton(onClick = { selected = DeviceDecision(row, DeviceAction.ConfirmAgent) }) {
                Text(stringResource(R.string.device_agent_review))
            }
        } else if (row.confirmChatRole != null) {
            TextButton(onClick = { selected = DeviceDecision(row, DeviceAction.ConfirmChat) }) {
                Text(stringResource(R.string.screen_logins_chat_review))
            }
        }
        if (!review.requestsOnly) {
            TextButton(onClick = { selected = DeviceDecision(row, DeviceAction.Revoke) }) {
                Text(stringResource(if (row.activated) R.string.screen_logins_revoke else R.string.login_withdraw))
            }
        }
    }
    selected?.let { decision ->
        val (title, impact, apply) = when (decision.action) {
            DeviceAction.Revoke -> if (decision.row.activated) {
                Triple(R.string.screen_logins_confirm, R.string.screen_logins_impact, R.string.screen_logins_revoke)
            } else {
                Triple(R.string.login_withdraw_confirm, R.string.login_withdraw_impact, R.string.login_withdraw)
            }
            DeviceAction.ConfirmAgent -> Triple(R.string.device_agent_title, R.string.device_agent_impact, R.string.device_agent_apply)
            DeviceAction.ConfirmChat -> if (decision.row.limitedScopes != null) {
                Triple(R.string.screen_logins_chat_title, R.string.screen_logins_limited_impact, R.string.screen_logins_limited_apply)
            } else {
                Triple(R.string.screen_logins_chat_title, R.string.screen_logins_chat_impact, R.string.screen_logins_chat_apply)
            }
            DeviceAction.AllowPairing -> Triple(R.string.pairing_allow_title, R.string.pairing_allow_impact, R.string.pairing_allow)
            DeviceAction.DenyPairing -> Triple(R.string.pairing_deny_title, R.string.pairing_deny_impact, R.string.pairing_deny)
        }
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(stringResource(title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(impact))
                    DeviceComparisonFields(review.comparison?.takeIf { it.row === decision.row })
                    DeviceDetails(decision.row)
                }
            },
            confirmButton = {
                Button(onClick = { review.choice.complete(decision) }) {
                    Text(stringResource(apply))
                }
            },
            dismissButton = {
                TextButton(onClick = { selected = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
    TextButton(onClick = { review.choice.complete(null) }) { Text(stringResource(R.string.screen_assistant_back)) }
}

@Composable
private fun DeviceComparisonFields(result: DeviceComparison?) {
    if (result == null) return
    when {
        result.checking -> Text(stringResource(R.string.login_device_checking))
        result.match == null -> Text(stringResource(R.string.login_device_unconfirmed))
        else -> {
            ManagementField(R.string.screen_management_user, result.match.user)
            ManagementField(R.string.screen_management_device, result.match.device)
            Text(stringResource(R.string.login_device_compare_hint))
        }
    }
}

@PreviewsDayNight
@Composable
private fun DeviceComparisonPreview() {
    val row = EnrolledOperator("review", "member", "Alex", "d".repeat(64), "member", "main", listOf("operator.read"), true)
    ElementPreview {
        Column {
            DeviceComparisonFields(DeviceComparison(row, VerifiedMatrixDevice("@alex:example.org", "EXAMPLE")))
            DeviceComparisonFields(DeviceComparison(row))
        }
    }
}

@Composable
private fun DeviceDetails(row: EnrolledOperator) {
    val status = when {
        row.suspended && row.activated -> R.string.screen_logins_suspended
        row.suspended -> R.string.screen_logins_suspended_pending
        row.pairingRequestedUntil != null -> R.string.pairing_pending
        row.assignmentChanged -> R.string.screen_logins_changed
        row.activated -> R.string.screen_logins_active
        else -> R.string.screen_logins_approved
    }
    row.pairingRequestedUntil?.let {
        Text(stringResource(R.string.pairing_requested_until, DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(it))))
    }
    Text(stringResource(status))
    if (row.suspended && row.assignmentChanged) Text(stringResource(R.string.screen_logins_changed))
    if (row.firstLoginPending && !row.suspended) Text(stringResource(R.string.screen_logins_pending_login))
    ManagementField(R.string.screen_member_name, row.name)
    ManagementField(R.string.screen_management_profile, row.profile)
    ManagementField(R.string.screen_management_operator, row.operator.chunked(8).joinToString(" "))
    ManagementField(R.string.screen_member_agent, row.agent)
    ManagementField(R.string.screen_management_role, row.role)
    if (row.suspended || row.limitedScopes != null) Text(stringResource(R.string.screen_logins_ceiling))
    row.scopes.forEach { Text(stringResource(scopeLabel(it))) }
    row.confirmAgentId?.let { ManagementField(R.string.device_agent_next, it) }
    row.confirmChatRole?.let { ManagementField(R.string.roles_next, it) }
    row.limitedScopes?.let { scopes ->
        Text(stringResource(R.string.screen_logins_limited))
        scopes.forEach { Text(stringResource(scopeLabel(it))) }
    }
}

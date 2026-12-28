/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import java.text.DateFormat
import java.util.Date

@Composable
private fun NodeRecipient(person: MemberRole) {
    val member = checkNotNull(person.existing)
    ManagementField(R.string.screen_member_name, member.displayName)
    ManagementField(R.string.screen_management_profile, member.profile)
    ManagementField(R.string.screen_member_agent, person.agent)
}

@Composable
private fun NodeAssignment(id: String, expiresAt: Long?) {
    Text(stringResource(R.string.screen_node_fingerprint))
    Text(id.chunked(8).joinToString(" "), fontFamily = FontFamily.Monospace)
    if (expiresAt != null) ManagementField(R.string.binding_setup_until, DateFormat.getDateTimeInstance().format(Date(expiresAt)))
}

@Composable
internal fun NodeDirectoryFields(form: NodeDirectory) {
    NodeRecipient(form.person)
    for (row in form.entries) {
        HorizontalDivider()
        NodeAssignment(row.id, row.expiresAt)
        if (row.binding == ProfileBinding.Linked || (form.canAssign && row.binding == ProfileBinding.Available)) {
            val linked = row.binding == ProfileBinding.Linked
            Text(stringResource(if (linked) R.string.binding_linked else R.string.binding_available))
            val action = if (linked) NodeAction.Unlink else NodeAction.Link
            TextButton(onClick = { form.select.complete(NodeChoice(row.id, action)) }) {
                Text(stringResource(if (linked) R.string.binding_review_remove else R.string.binding_review))
            }
        }
        if (row.expiresAt != null) {
            TextButton(onClick = { form.select.complete(NodeChoice(row.id, NodeAction.Withdraw)) }) {
                Text(stringResource(R.string.assign_check_withdraw))
            }
        }
    }
    if (form.canAssign) {
        NewNodeFields(form)
    } else {
        Text(stringResource(if (form.entries.isEmpty()) R.string.binding_none else R.string.binding_remove_only))
    }
    TextButton(onClick = { form.select.complete(null) }) { Text(stringResource(R.string.screen_assistant_back)) }
}

@Composable
private fun NewNodeFields(form: NodeDirectory) {
    var value by remember(form) { mutableStateOf("") }
    val id = nodeFingerprint(value)
    if (form.entries.isNotEmpty()) {
        HorizontalDivider()
        Text(stringResource(R.string.binding_another))
    }
    Text(stringResource(R.string.assign_hint))
    OutlinedTextField(
        value = value,
        onValueChange = { if (it.length <= 128) value = it },
        label = { Text(stringResource(R.string.screen_node_fingerprint)) },
        isError = value.isNotBlank() && id == null,
    )
    Button(
        enabled = id != null && form.entries.none { it.id == id },
        onClick = { id?.let { form.select.complete(NodeChoice(it, NodeAction.Assign)) } },
    ) { Text(stringResource(R.string.assign_preview)) }
}

@Composable
internal fun NodeConfirmationFields(plan: NodeConfirmation) {
    NodeRecipient(plan.person)
    NodeAssignment(plan.choice.id, plan.expiresAt)
    val action = plan.choice.action
    if (action.isBinding) {
        Text(stringResource(if (action == NodeAction.Link) R.string.binding_link_hint else R.string.binding_unlink_hint))
        for (impact in plan.affected) {
            HorizontalDivider()
            Text(impact.provider)
            AgentPermissions(impact.grants)
        }
    } else {
        Text(stringResource(if (action == NodeAction.Withdraw) R.string.assign_remove_hint else R.string.assign_confirm_hint))
        Text(stringResource(if (plan.unlistedFullPairing) R.string.assign_open else R.string.assign_closed))
    }
    Button(onClick = { plan.approve.complete(true) }) {
        val label = when (action) {
            NodeAction.Assign -> R.string.assign_confirm
            NodeAction.Withdraw -> R.string.assign_withdraw
            NodeAction.Link -> R.string.binding_link
            NodeAction.Unlink -> R.string.binding_unlink
        }
        Text(stringResource(label))
    }
    TextButton(onClick = { plan.approve.complete(false) }) { Text(stringResource(android.R.string.cancel)) }
}

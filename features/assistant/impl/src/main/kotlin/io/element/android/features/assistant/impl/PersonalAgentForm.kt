/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import kotlinx.coroutines.CompletableDeferred

internal data class AgentDraft(val name: String, val pairing: Boolean)

internal class PersonalAgentForm(val previous: AgentReceipt?) {
    val draft = CompletableDeferred<AgentDraft?>()
    var proposal by mutableStateOf<AgentProposal?>(null)
    val confirm = CompletableDeferred<Boolean>()
}

@Composable
internal fun AgentResult(receipt: AgentReceipt, inspect: (() -> Unit)? = null) {
    Text(stringResource(when (receipt.state) {
        AgentReceipt.State.Configured -> R.string.screen_agent_configured
        AgentReceipt.State.Unconfirmed -> R.string.screen_agent_incomplete
        AgentReceipt.State.CheckConfig -> R.string.screen_agent_changed
    }))
    ManagementField(R.string.screen_member_agent, receipt.currentName)
    if (receipt.currentName != receipt.proposal.name) {
        ManagementField(R.string.agent_name_at_setup, receipt.proposal.name)
    }
    ManagementField(R.string.screen_agent_reference, receipt.proposal.id)
    if (receipt.state == AgentReceipt.State.Configured) {
        AgentPermissions(receipt.proposal)
    } else if (inspect != null) {
        TextButton(onClick = inspect) { Text(stringResource(R.string.screen_agent_inspect)) }
    }
    HorizontalDivider()
}

@Composable
private fun AgentPermissions(plan: AgentProposal) {
    plan.scopes.forEach { Text(stringResource(scopeLabel(it))) }
    if (plan.pairing) Text(stringResource(R.string.screen_agent_pairing_hint))
}

@Composable
internal fun AgentFields(form: PersonalAgentForm) {
    var name by remember(form) { mutableStateOf("") }
    var sent by remember(form) { mutableStateOf(false) }
    var pairing by remember(form) { mutableStateOf(false) }
    form.previous?.let { AgentResult(it) }
    Text(stringResource(R.string.screen_agent_explain))
    OutlinedTextField(
        value = name,
        onValueChange = { name = it },
        singleLine = true,
        enabled = !sent,
        label = { Text(stringResource(R.string.screen_agent_name)) },
    )
    Text(stringResource(R.string.screen_management_read))
    Row(
        Modifier.toggleable(value = pairing, enabled = !sent, role = Role.Checkbox, onValueChange = { pairing = it }).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(checked = pairing, enabled = !sent, onCheckedChange = null)
        Text(stringResource(R.string.screen_management_personal_pairing))
    }
    if (pairing) Text(stringResource(R.string.screen_agent_pairing_hint))
    Button(enabled = !sent && validAgentName(name.trim()), onClick = {
        if (form.draft.complete(AgentDraft(name.trim(), pairing))) sent = true
    }) { Text(stringResource(R.string.screen_agent_preview)) }
    TextButton(onClick = {
        form.draft.complete(null)
        form.confirm.complete(false)
    }) { Text(stringResource(R.string.screen_assistant_back)) }
    val proposal = form.proposal ?: return
    AlertDialog(
        onDismissRequest = { form.confirm.complete(false) },
        title = { Text(stringResource(R.string.screen_agent_confirm)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ManagementField(R.string.screen_agent_name, proposal.name)
                ManagementField(R.string.screen_agent_reference, proposal.id)
                Text(stringResource(R.string.screen_agent_explain))
                AgentPermissions(proposal)
            }
        },
        confirmButton = {
            Button(onClick = { form.confirm.complete(true) }) { Text(stringResource(R.string.screen_management_submit)) }
        },
        dismissButton = {
            TextButton(onClick = { form.confirm.complete(false) }) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@PreviewsDayNight
@Composable
internal fun AgentFieldsPreview() = ElementPreview {
    val last = AgentReceipt(AgentProposal("Sky", "personal-" + "a".repeat(32)), AgentReceipt.State.Configured)
    Column { AgentFields(remember { PersonalAgentForm(last) }) }
}

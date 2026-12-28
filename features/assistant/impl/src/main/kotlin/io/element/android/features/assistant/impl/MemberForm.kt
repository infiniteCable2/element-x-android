/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CompletableDeferred

internal class MemberForm(
    val account: String,
    options: List<MemberRole>,
    prepared: AgentReceipt? = null,
    val answer: CompletableDeferred<MemberDraft?> = CompletableDeferred(),
    val selectedMember: MemberRole? = null,
    private val lastSetup: AgentReceipt? = null,
) {
    val roles = if (prepared == null) options else listOf(prepared.matchingRole(options))
    val preparedName = prepared?.currentName

    fun setupWarning(role: MemberRole): Int? {
        val receipt = lastSetup?.takeIf { it.proposal.id == role.agent } ?: return null
        return when (receipt.state) {
            AgentReceipt.State.Unconfirmed -> R.string.member_setup_unconfirmed
            AgentReceipt.State.CheckConfig -> R.string.member_setup_changed
            AgentReceipt.State.Configured -> null
        }
    }

    init {
        require(selectedMember == null || (selectedMember.existing != null && roles.singleOrNull() === selectedMember))
    }
}

@Composable
internal fun MemberFields(form: MemberForm, directory: MemberDirectory? = null) {
    key(form, directory) { MemberEditor(form, directory) }
}

@Composable
private fun MemberEditor(form: MemberForm, directory: MemberDirectory?) {
    var name by remember(form) { mutableStateOf("") }
    var sender by remember(form) { mutableStateOf("") }
    var selected by remember(form) { mutableStateOf(form.selectedMember) }
    var review by remember(form) { mutableStateOf<MemberDraft?>(null) }
    val existing = form.roles.first().existing != null
    val explanation = if (existing) R.string.screen_member_existing_hint else R.string.screen_member_explain
    Text(stringResource(explanation))
    if (!existing) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            singleLine = true,
            label = { Text(stringResource(R.string.screen_member_name)) },
        )
    }
    val recipient = directory?.let { remember { MemberRecipient(it) } }
    val chosen = recipient?.let { MemberPicker(it) { sender = "" } }
    if (chosen == null) {
        OutlinedTextField(
            value = sender,
            onValueChange = { sender = it },
            singleLine = true,
            label = { Text(stringResource(R.string.screen_management_user)) },
            placeholder = { Text("@name:example.org") },
        )
    } else {
        ManagementField(R.string.screen_management_user, chosen)
    }
    ManagementField(R.string.screen_management_gateway, form.account)
    for (role in form.roles) {
        if (form.selectedMember != null) {
            RoleDetails(role, form)
        } else {
            Row {
                RadioButton(selected = role === selected, onClick = { selected = role })
                Column { RoleDetails(role, form) }
            }
        }
    }
    val draft = selected?.let { MemberDraft(it.existing?.displayName ?: name.trim(), chosen ?: sender.trim(), it) }
    Button(enabled = draft?.valid() == true, onClick = { review = draft }) {
        Text(stringResource(R.string.screen_member_review))
    }
    TextButton(onClick = { form.answer.complete(null) }) { Text(stringResource(R.string.screen_assistant_back)) }
    if (review != null && review != draft) {
        LaunchedEffect(review) { review = null }
        return
    }
    review?.let { proposal ->
        AlertDialog(
            onDismissRequest = { review = null },
            title = { Text(stringResource(if (existing) R.string.screen_member_existing_confirm else R.string.screen_member_issue)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (!existing) ManagementField(R.string.screen_member_name, proposal.name)
                    ManagementField(R.string.screen_management_user, proposal.sender)
                    ManagementField(R.string.screen_management_gateway, form.account)
                    RoleDetails(proposal.role, form)
                    Text(stringResource(explanation))
                }
            },
            confirmButton = {
                var checking by remember(proposal) { mutableStateOf(false) }
                if (checking) {
                    LaunchedEffect(proposal) {
                        val confirmed = recipient?.confirm(proposal.sender) == true
                        if (review === proposal) {
                            if (confirmed) form.answer.complete(proposal) else review = null
                        }
                    }
                }
                Button(enabled = !checking, onClick = {
                    if (chosen == null) form.answer.complete(proposal) else checking = true
                }) {
                    Text(stringResource(R.string.screen_management_submit))
                }
            },
            dismissButton = {
                TextButton(onClick = { review = null }) { Text(stringResource(R.string.screen_assistant_back)) }
            },
        )
    }
}

@Composable
private fun RoleDetails(role: MemberRole, form: MemberForm) {
    val preparedName = form.preparedName
    form.setupWarning(role)?.let { Text(stringResource(it)) }
    role.existing?.let {
        ManagementField(R.string.screen_member_name, it.displayName)
        ManagementField(R.string.screen_management_profile, it.profile)
    }
    if (preparedName == null) {
        ManagementField(R.string.screen_management_role, role.name)
        ManagementField(R.string.screen_member_agent, role.agent)
    } else {
        ManagementField(R.string.screen_member_agent, preparedName)
        ManagementField(R.string.screen_agent_reference, role.agent)
    }
    role.scopes.forEach { Text(stringResource(scopeLabel(it))) }
}

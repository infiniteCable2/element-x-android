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

private fun deviceLabel(method: String) = when (method) {
    MANAGEMENT_SITES -> R.string.site_title
    MANAGEMENT_OFFERS -> R.string.offer_title
    MANAGEMENT_NODES -> R.string.assign_nodes
    else -> error("Unknown management method")
}

@Composable
internal fun MemberDeviceActions(
    actions: Set<String>,
    pending: Map<String, MemberReadback>,
    edit: (String) -> Unit,
    recheck: (MemberReadback) -> Unit,
) {
    for (method in deviceActions(actions)) {
        val expected = pending[method]
        if (expected == null) {
            TextButton(onClick = { edit(method) }) { Text(stringResource(deviceLabel(method))) }
        } else {
            Button(onClick = { recheck(expected) }) { Text(stringResource(expected.label)) }
        }
    }
}

@Composable
internal fun MemberDeviceFields(menu: MemberDeviceMenu) {
    val member = checkNotNull(menu.person.existing)
    ManagementField(R.string.screen_member_name, member.displayName)
    ManagementField(R.string.screen_management_profile, member.profile)
    ManagementField(R.string.screen_member_agent, menu.person.agent)
    ManagementField(R.string.screen_management_role, menu.person.name)
    if (menu.methods.isEmpty()) Text(stringResource(R.string.screen_member_devices_empty))
    for (method in menu.methods) {
        TextButton(onClick = { menu.select.complete(method) }) { Text(stringResource(deviceLabel(method))) }
    }
    TextButton(onClick = { menu.select.complete(null) }) { Text(stringResource(R.string.screen_assistant_back)) }
}

@Composable
internal fun MemberSelectionFields(form: MemberSelection) {
    Text(stringResource(R.string.roles_person_hint))
    for (row in form.people) {
        HorizontalDivider()
        val member = checkNotNull(row.existing)
        ManagementField(R.string.screen_member_name, member.displayName)
        ManagementField(R.string.screen_management_profile, member.profile)
        ManagementField(R.string.screen_management_role, row.name)
        val action = when (form.method) {
            MANAGEMENT_NODES -> R.string.assign_nodes
            MANAGEMENT_OFFERS -> R.string.offer_view
            MANAGEMENT_SITES -> R.string.site_view
            else -> R.string.roles_view
        }
        TextButton(onClick = { form.select.complete(row) }) { Text(stringResource(action)) }
    }
    TextButton(onClick = { form.select.complete(null) }) { Text(stringResource(R.string.screen_assistant_back)) }
}

@Composable
private fun RoleDetails(row: MemberRole, label: Int) {
    ManagementField(label, row.name)
    row.scopes.forEach { Text(stringResource(scopeLabel(it))) }
}

@Composable
internal fun RoleSelectionFields(form: RoleSelection) {
    var selected by remember(form) { mutableStateOf<MemberRole?>(null) }
    val member = checkNotNull(form.current.existing)
    ManagementField(R.string.screen_member_name, member.displayName)
    ManagementField(R.string.screen_management_profile, member.profile)
    ManagementField(R.string.screen_member_agent, form.current.agent)
    RoleDetails(form.current, R.string.roles_current)
    if (form.choices.isEmpty() && form.newReader == null) Text(stringResource(R.string.roles_no_change))
    form.newReader?.let { row ->
        HorizontalDivider()
        Text(stringResource(R.string.reader_missing))
        TextButton(onClick = { selected = row }) { Text(stringResource(R.string.reader_review)) }
    }
    for (row in form.choices) {
        HorizontalDivider()
        RoleDetails(row, R.string.roles_available)
        TextButton(onClick = { selected = row }) { Text(stringResource(R.string.roles_compare)) }
    }
    TextButton(onClick = { form.select.complete(null) }) { Text(stringResource(R.string.screen_assistant_back)) }
    selected?.let { row ->
        val creating = row === form.newReader
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(stringResource(if (creating) R.string.reader_confirm else R.string.roles_confirm)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ManagementField(R.string.screen_member_name, member.displayName)
                    ManagementField(R.string.screen_management_profile, member.profile)
                    ManagementField(R.string.screen_member_agent, form.current.agent)
                    RoleDetails(form.current, R.string.roles_current)
                    RoleDetails(row, R.string.roles_next)
                    Text(stringResource(if (creating) R.string.reader_impact else R.string.roles_impact))
                }
            },
            confirmButton = {
                Button(onClick = { form.select.complete(row) }) { Text(stringResource(if (creating) R.string.reader_create else R.string.roles_apply)) }
            },
            dismissButton = {
                TextButton(onClick = { selected = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

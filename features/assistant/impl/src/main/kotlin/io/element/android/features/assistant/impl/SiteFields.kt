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

@Composable
internal fun SiteSelectionFields(form: SiteSelection) {
    var selected by remember(form) { mutableStateOf<SiteChoice?>(null) }
    val member = checkNotNull(form.person.existing)
    ManagementField(R.string.screen_member_name, member.displayName)
    ManagementField(R.string.screen_member_agent, form.person.agent)
    if (form.create != null) {
        Text(stringResource(R.string.site_first))
        TextButton(onClick = { selected = form.create }) { Text(stringResource(R.string.site_start)) }
    } else if (form.sites.isEmpty()) {
        Text(stringResource(R.string.site_empty))
    }
    for (site in form.sites) {
        HorizontalDivider()
        ManagementField(R.string.screen_inventory_location, site.name)
        Text(site.id)
        val state = when {
            site.delegated -> R.string.site_in_force
            site.visible -> R.string.site_visible
            else -> R.string.site_invisible
        }
        Text(stringResource(state))
        for (choice in site.actions) {
            TextButton(onClick = { selected = choice }) { Text(stringResource(choice.action.label)) }
        }
        if (site.visible && !site.delegated && site.actions.none { it.action == SiteAction.Hide }) {
            Text(stringResource(R.string.site_blocked))
        }
    }
    TextButton(onClick = { form.select.complete(null) }) { Text(stringResource(R.string.screen_assistant_back)) }
    selected?.let { row ->
        val action = row.action
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(stringResource(action.label)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ManagementField(R.string.screen_member_name, member.displayName)
                    ManagementField(R.string.screen_management_profile, member.profile)
                    ManagementField(R.string.screen_member_agent, form.person.agent)
                    form.target(row)?.let { site ->
                        ManagementField(R.string.screen_inventory_location, site.name)
                        Text(site.id)
                    }
                    if (form.create != null && action == SiteAction.Show) Text(stringResource(R.string.site_create_with_location))
                    Text(stringResource(action.hint))
                }
            },
            confirmButton = {
                Button(onClick = { form.select.complete(row) }) { Text(stringResource(action.label)) }
            },
            dismissButton = {
                TextButton(onClick = { selected = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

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
internal fun OfferSelectionFields(form: OfferSelection) {
    var selected by remember(form) { mutableStateOf<OfferChoice?>(null) }
    val member = checkNotNull(form.person.existing)
    ManagementField(R.string.screen_member_name, member.displayName)
    ManagementField(R.string.screen_member_agent, form.person.agent)
    val hint = when {
        !form.canOffer -> R.string.offer_withdraw_only
        form.choices.isEmpty() -> R.string.offer_empty
        else -> R.string.offer_hint
    }
    Text(stringResource(hint))
    if (!form.canOffer && form.choices.isEmpty()) Text(stringResource(R.string.offer_empty))
    for (row in form.choices) {
        HorizontalDivider()
        ManagementField(if (row.offered) R.string.offer_pending else R.string.offer_available, row.device.name)
        Text(row.device.provider + " · " + row.device.id)
        TextButton(onClick = { selected = row }) {
            Text(stringResource(if (row.offered) R.string.offer_remove else R.string.offer_add))
        }
    }
    TextButton(onClick = { form.select.complete(null) }) { Text(stringResource(R.string.screen_assistant_back)) }
    selected?.let { row ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(stringResource(if (row.offered) R.string.offer_remove else R.string.offer_add)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ManagementField(R.string.screen_member_name, member.displayName)
                    ManagementField(R.string.screen_management_profile, member.profile)
                    ManagementField(R.string.screen_member_agent, form.person.agent)
                    Text(row.device.name)
                    Text(row.device.provider + " · " + row.device.id)
                    AgentPermissions(row.device)
                    Text(stringResource(if (row.offered) R.string.offer_remove_hint else R.string.offer_hint))
                }
            },
            confirmButton = {
                Button(onClick = { form.select.complete(row) }) {
                    Text(stringResource(if (row.offered) R.string.offer_remove_confirm else R.string.offer_add_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { selected = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}

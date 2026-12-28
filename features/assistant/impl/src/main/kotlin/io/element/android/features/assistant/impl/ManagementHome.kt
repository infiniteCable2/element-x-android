/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

// Only actions that can start a flow. Editing a directory entry also requires the directory itself.
internal fun peopleActions(methods: Set<String>): Set<String> = methods.filterTo(mutableSetOf()) { method ->
    when (method) {
        MANAGEMENT_DIRECTORY, PERSONAL_AGENT -> true
        MemberInvitation.INVITE, MANAGEMENT_ROLE, MANAGEMENT_SITES, MANAGEMENT_OFFERS, MANAGEMENT_NODES -> MemberInvitation.OPTIONS in methods
        else -> false
    }
}

enum class ManagementSection(@StringRes val title: Int, @StringRes val hint: Int) {
    Requests(R.string.screen_management_requests, R.string.management_inbox_hint),
    People(R.string.management_people, R.string.management_people_hint),
    Devices(R.string.screen_logins_title, R.string.management_devices_hint),
    Gateway(R.string.gateway_status_title, R.string.gateway_status_hint),
    Settings(R.string.reaction_title, R.string.reaction_hint),
    Key(R.string.management_key_title, R.string.management_key_hint);

    companion object {
        internal fun available(methods: Set<String>) = entries.filterTo(mutableSetOf()) { section ->
            when (section) {
                Requests -> "users.enrollment.list" in methods
                People -> peopleActions(methods).isNotEmpty()
                Devices -> PERSONAL_DEVICES in methods
                Gateway -> MANAGEMENT_STATUS in methods
                Settings -> MANAGEMENT_SETTINGS in methods
                Key -> true
            }
        }
    }
}

/** The home tab contains no protected data. Details stay in the secure foreground-only console. */
@Composable
fun ManagementHome(
    list: LazyListState,
    available: Set<ManagementSection>,
    openAccounts: (() -> Unit)? = null,
    open: (ManagementSection) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = list,
        contentPadding = PaddingValues(bottom = 96.dp),
    ) {
        if (openAccounts != null && available.isNotEmpty()) {
            item(key = "gateway") { ListItem(headlineContent = { Text(stringResource(R.string.screen_accounts_gateway)) }) }
        }
        items(ManagementSection.entries.filter { it in available }, key = { it.name }) { page ->
            ListItem(
                headlineContent = { Text(stringResource(page.title)) },
                supportingContent = { Text(stringResource(page.hint)) },
                modifier = Modifier.clickable { open(page) },
            )
        }
        if (openAccounts != null) {
            item(key = "matrix") {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.screen_accounts_title)) },
                    supportingContent = { Text(stringResource(R.string.screen_accounts_read_only)) },
                    modifier = Modifier.clickable(onClick = openAccounts),
                )
            }
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import android.content.Intent
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.assistant.impl.AssistantConsoleNavigation
import io.element.android.features.assistant.impl.ManagementSection
import io.element.android.features.assistant.impl.managementEntryVisible
import io.element.android.features.assistant.impl.R as WorkR
import io.element.android.libraries.designsystem.components.preferences.PreferencePage
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.x.R

@Composable
internal fun AssistantSection(title: String) {
    Text(
        title, Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp).semantics { heading() },
        style = ElementTheme.typography.fontBodyMdMedium, color = ElementTheme.colors.textSecondary,
    )
}

@Composable
internal fun AssistantPreferences(account: SessionId, back: () -> Unit) {
    AssistantPreferencesContent(account, managementEntryVisible(account), back)
}

@Composable
internal fun AssistantPreferencesContent(account: SessionId, showManagementKey: Boolean, back: () -> Unit) {
    val context = LocalContext.current
    fun phone(tools: Boolean) {
        context.startActivity(
            Intent(context, AssistantSettingsActivity::class.java).putExtra("sessionId", account.value)
                .putExtra(AssistantSettingsActivity.OPEN_TOOLS, tools)
        )
    }
    PreferencePage(stringResource(R.string.screen_assist_settings), onBackClick = back) {
        AssistantSection(stringResource(R.string.screen_assist_local))
        SettingsItem(R.string.screen_assist_voice, stringResource(R.string.screen_assist_voice_hint), leading = CompoundIcons.MicOn()) { phone(false) }
        SettingsItem(R.string.assistant_home_phone, stringResource(R.string.assistant_home_phone_detail), leading = CompoundIcons.Mobile()) { phone(true) }
        AssistantSection(stringResource(R.string.screen_assist_devices))
        SettingsItem(WorkR.string.screen_inventory_places, stringResource(R.string.screen_assist_locations_hint), leading = CompoundIcons.LocationPin()) {
            AssistantConsoleNavigation.inventory(context, account, sites = true)
        }
        AssistantSection(stringResource(R.string.screen_assist_connection))
        SettingsItem(R.string.assistant_home_gateway, stringResource(R.string.assistant_home_gateway_detail), leading = CompoundIcons.Computer()) {
            AssistantConsoleNavigation.open(context, account, devices = true)
        }
        SettingsItem(WorkR.string.screen_invitation_title, stringResource(WorkR.string.screen_invitation_hint)) {
            AssistantConsoleNavigation.invitation(context, account)
        }
        if (showManagementKey) {
            val section = ManagementSection.Key
            SettingsItem(section.title, stringResource(section.hint), leading = CompoundIcons.Computer()) {
                AssistantConsoleNavigation.management(context, account, section)
            }
        }
        SettingsItem(R.string.screen_assist_requests, stringResource(R.string.screen_assist_requests_hint), leading = CompoundIcons.History()) {
            AssistantConsoleNavigation.open(context, account)
        }
    }
}

@PreviewsDayNight
@Composable
internal fun AssistantPreferencesPreview() = ElementPreview { AssistantPreferences(SessionId("@user:example.org")) {} }

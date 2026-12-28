/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import java.text.DateFormat
import java.util.Date

@Composable
internal fun MessageSettingFields(setting: MessageSetting) {
    Text(stringResource(setting.field.description))
    SettingPanel {
        if (setting.value == setting.effective && setting.value == setting.live) {
            ManagementField(R.string.reaction_active, stringResource(setting.field.label(setting.value)))
        } else {
            ManagementField(R.string.reaction_file, stringResource(setting.field.label(setting.value)))
            if (setting.value != setting.effective) {
                ManagementField(R.string.reaction_effective, stringResource(setting.field.label(setting.effective)))
            }
            ManagementField(R.string.reaction_runtime, stringResource(setting.field.label(setting.live)))
        }
        if (setting.field == MessageField.Reactions) {
            Text(
                text = stringResource(R.string.reaction_counts, setting.channels, setting.accounts),
                style = ElementTheme.typography.fontBodySmRegular,
                color = ElementTheme.colors.textSecondary,
            )
        }
    }
    Text(stringResource(R.string.reaction_pick), style = ElementTheme.typography.fontHeadingSmMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        setting.options.distinctBy(setting.field::label).forEach { option ->
            OutlinedButton(onClick = { setting.select.complete(option) }) { Text(stringResource(setting.field.label(option))) }
        }
    }
    MessageSettingHistory(setting)
    TextButton(onClick = { setting.select.complete(null) }) { Text(stringResource(R.string.reaction_cancel)) }
}

@Composable
private fun SettingPanel(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = ElementTheme.colors.bgSubtlePrimary,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun MessageSettingHistory(setting: MessageSetting) {
    Text(stringResource(R.string.reaction_history), style = ElementTheme.typography.fontHeadingSmMedium)
    if (setting.history.isEmpty()) {
        Text(stringResource(R.string.reaction_no_history))
        return
    }
    val locale = LocalConfiguration.current.locales[0]
    val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
    setting.history.forEach { change ->
        SettingPanel {
            Text(
                text = date.format(Date(change.atMs)),
                style = ElementTheme.typography.fontBodySmRegular,
                color = ElementTheme.colors.textSecondary,
            )
            Text(stringResource(R.string.reaction_transition, stringResource(setting.field.label(change.before)), stringResource(setting.field.label(change.after))))
            if (change.before in setting.options) {
                TextButton(onClick = { setting.select.complete(change.before) }) {
                    Text(stringResource(R.string.reaction_restore), color = ElementTheme.colors.textActionAccent)
                }
            }
        }
    }
}

@Composable
internal fun MessageSettingConfirmation(plan: MessageReview) {
    Text(stringResource(plan.field.question), style = ElementTheme.typography.fontHeadingSmMedium)
    SettingPanel {
        ManagementField(R.string.reaction_file, stringResource(plan.field.label(plan.before)))
        ManagementField(R.string.reaction_next, stringResource(plan.field.label(plan.after)))
    }
    if (plan.field == MessageField.Notices && plan.after == MessageAudience.All) {
        Text(stringResource(R.string.notice_exposure), color = ElementTheme.colors.textPrimary)
    }
    Text(stringResource(plan.effect.label))
    if (plan.effect != ChangeEffect.Restart) {
        Button(onClick = { plan.confirm.complete(true) }) { Text(stringResource(R.string.reaction_save)) }
    }
    TextButton(onClick = { plan.confirm.complete(false) }) { Text(stringResource(R.string.reaction_cancel)) }
}

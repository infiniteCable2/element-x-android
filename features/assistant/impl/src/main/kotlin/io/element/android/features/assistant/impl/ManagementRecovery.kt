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

internal enum class KeyChange(val title: Int, val hint: Int) {
    Prepare(R.string.screen_rekey_prepare, R.string.screen_rekey_explain),
    Activate(R.string.screen_rekey_activate, R.string.screen_rekey_login),
    Discard(R.string.screen_rekey_discard, R.string.screen_rekey_discard_hint),
}

@Composable
internal fun ManagementRecovery(operator: String, active: String, pending: String?, decide: (KeyChange) -> Unit) {
    var choice by remember(operator, active, pending) { mutableStateOf<KeyChange?>(null) }
    HorizontalDivider()
    if (pending == null) {
        TextButton(onClick = { choice = KeyChange.Prepare }) { Text(stringResource(KeyChange.Prepare.title)) }
    } else {
        ManagementField(R.string.screen_rekey_fingerprint, pending)
        Text(stringResource(R.string.screen_rekey_register))
        Button(onClick = { choice = KeyChange.Activate }) { Text(stringResource(KeyChange.Activate.title)) }
        TextButton(onClick = { choice = KeyChange.Discard }) { Text(stringResource(KeyChange.Discard.title)) }
    }

    val selected = choice ?: return
    AlertDialog(
        onDismissRequest = { choice = null },
        title = { Text(stringResource(selected.title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(selected.hint))
                ManagementField(R.string.screen_management_personal, operator)
                ManagementField(R.string.screen_management_key, active)
                pending?.let { ManagementField(R.string.screen_rekey_fingerprint, it) }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (choice == selected) {
                    choice = null
                    decide(selected)
                }
            }) { Text(stringResource(R.string.screen_management_submit)) }
        },
        dismissButton = { TextButton(onClick = { choice = null }) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@PreviewsDayNight
@Composable
internal fun ManagementRecoveryPreview() = ElementPreview {
    Column { ManagementRecovery("a".repeat(64), "b".repeat(64), "c".repeat(64)) {} }
}

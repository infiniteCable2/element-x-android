/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import io.element.android.libraries.designsystem.components.preferences.PreferenceSwitch
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.ListItem
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.x.R

@Composable
internal fun AssistantToolboxConnectionSettings(
    status: AssistantToolboxStatus,
    standalone: Boolean = false,
    onStandaloneChanged: (Boolean) -> Unit = {},
    onPair: () -> Unit,
) {
    val pairingLabel = when (status.pairing) {
        AssistantToolboxStatus.Pairing.Loading -> R.string.screen_assistant_toolbox_pairing_loading
        AssistantToolboxStatus.Pairing.Missing -> R.string.screen_assistant_toolbox_pairing_missing
        AssistantToolboxStatus.Pairing.Saved -> R.string.screen_assistant_toolbox_pairing_saved
        AssistantToolboxStatus.Pairing.Unavailable -> R.string.screen_assistant_toolbox_pairing_unavailable
    }
    ListItem(content = { Text(stringResource(pairingLabel)) })
    if (status.pairing == AssistantToolboxStatus.Pairing.Saved) {
        val connectionLabel = when (status.connection) {
            AssistantToolboxStatus.Connection.Idle -> if (standalone) R.string.screen_assistant_toolbox_connection_connecting
            else R.string.screen_assistant_toolbox_connection_idle
            AssistantToolboxStatus.Connection.Connecting -> R.string.screen_assistant_toolbox_connection_connecting
            AssistantToolboxStatus.Connection.Connected -> R.string.screen_assistant_toolbox_connection_connected
        }
        val failureLabel = when (status.lastFailure) {
            AssistantToolboxStatus.Failure.Rejected -> R.string.screen_assistant_toolbox_connection_rejected
            AssistantToolboxStatus.Failure.TimedOut -> R.string.screen_assistant_toolbox_connection_timeout
            AssistantToolboxStatus.Failure.Unavailable -> R.string.screen_assistant_toolbox_connection_failed
            null -> null
        }
        ListItem(
            content = { Text(stringResource(connectionLabel)) },
            supportingContent = if (failureLabel == null) null else { { Text(stringResource(failureLabel)) } },
        )
        PreferenceSwitch(
            title = stringResource(R.string.screen_assistant_toolbox_standalone),
            subtitle = stringResource(R.string.screen_assistant_toolbox_standalone_description),
            isChecked = standalone,
            onCheckedChange = onStandaloneChanged,
        )
    }
    if (status.pairing != AssistantToolboxStatus.Pairing.Loading) {
        val actionLabel = if (status.pairing == AssistantToolboxStatus.Pairing.Missing) {
            R.string.screen_room_details_node_title
        } else {
            R.string.screen_assistant_toolbox_pair_again
        }
        ListItem(content = { Text(stringResource(actionLabel)) }, onClick = onPair)
    }
}

internal class AssistantToolboxStatusPreviewProvider : PreviewParameterProvider<AssistantToolboxStatus> {
    private val saved = AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved)
    override val values = sequenceOf(
        AssistantToolboxStatus(),
        AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Missing),
        AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Unavailable),
        saved,
        saved.copy(connection = AssistantToolboxStatus.Connection.Connecting),
        saved.copy(connection = AssistantToolboxStatus.Connection.Connected),
        saved.copy(lastFailure = AssistantToolboxStatus.Failure.Rejected),
    )
}

@PreviewsDayNight
@Composable
private fun AssistantToolboxConnectionSettingsPreview(@PreviewParameter(AssistantToolboxStatusPreviewProvider::class) status: AssistantToolboxStatus) {
    ElementPreview {
        Column { AssistantToolboxConnectionSettings(status, onPair = {}) }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Button
import io.element.android.libraries.designsystem.theme.components.SecureTextField
import io.element.android.libraries.designsystem.theme.components.Surface
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.designsystem.theme.components.TextButton
import io.element.android.libraries.designsystem.theme.components.TextField
import io.element.android.features.androidtoolbox.api.AssistantNodePairing
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.x.R
import kotlinx.coroutines.launch

private enum class AssistantNodePairingState { Idle, Working, Paired, InvalidSetup, UnverifiedChat, Failed }

@Composable
internal fun AssistantNodePairingDialog(chat: AssistantChat, pairing: AssistantNodePairing, onDismiss: () -> Unit,
    prepare: suspend () -> Boolean = { true }, onPaired: suspend () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(AssistantNodePairingState.Idle) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        PairingContent(state, knownDevice = chat.confirmedAssistantDeviceId, onSubmit = { device, code ->
            if (state != AssistantNodePairingState.Working) {
                state = AssistantNodePairingState.Working
                scope.launch {
                    if (!prepare()) {
                        state = AssistantNodePairingState.UnverifiedChat
                        return@launch
                    }
                    state = when (pairing.pair(chat.sessionId.value, chat.roomId.value, device, code)) {
                        AssistantNodePairing.Outcome.Paired -> { onPaired(); AssistantNodePairingState.Paired }
                        AssistantNodePairing.Outcome.InvalidSetup -> AssistantNodePairingState.InvalidSetup
                        AssistantNodePairing.Outcome.UnverifiedChat -> AssistantNodePairingState.UnverifiedChat
                        AssistantNodePairing.Outcome.Failed -> AssistantNodePairingState.Failed
                    }
                }
            }
        }, onDismiss = onDismiss)
    }
}

@Composable
private fun PairingContent(state: AssistantNodePairingState, knownDevice: String? = null, onSubmit: (String, String) -> Unit, onDismiss: () -> Unit) {
    // Deliberately not rememberSaveable: bootstrap credentials must never enter a saved instance or a screenshot.
    val device = remember(knownDevice) { TextFieldState(knownDevice.orEmpty()) }
    val code = remember(knownDevice) { TextFieldState() }
    val working = state == AssistantNodePairingState.Working
    val paired = state == AssistantNodePairingState.Paired
    Surface(shape = RoundedCornerShape(24.dp), color = ElementTheme.colors.bgCanvasDefault) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.screen_room_details_node_title), style = ElementTheme.typography.fontHeadingSmMedium)
            Text(stringResource(R.string.screen_room_details_node_description))
            if (!paired) {
                if (knownDevice == null) TextField(
                    state = device,
                    inputTransformation = InputTransformation.maxLength(255),
                    label = stringResource(R.string.screen_room_details_node_device),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    enabled = !working,
                    modifier = Modifier.fillMaxWidth(),
                )
                SecureTextField(
                    state = code,
                    inputTransformation = InputTransformation.maxLength(16_384),
                    label = stringResource(R.string.screen_room_details_node_code),
                    enabled = !working,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            val status = when (state) {
                AssistantNodePairingState.Idle -> null
                AssistantNodePairingState.Working -> R.string.screen_room_details_node_working
                AssistantNodePairingState.Paired -> R.string.screen_room_details_node_paired
                AssistantNodePairingState.InvalidSetup -> R.string.screen_room_details_node_invalid
                AssistantNodePairingState.UnverifiedChat -> R.string.screen_room_details_node_unverified
                AssistantNodePairingState.Failed -> R.string.screen_room_details_node_failed
            }
            if (status != null) Text(stringResource(status))
            if (!paired) {
                Button(
                    text = stringResource(R.string.screen_room_details_node_pair),
                    enabled = !working && device.text.isNotBlank() && code.text.isNotBlank(),
                    showProgress = working,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val submitted = code.text.toString()
                        code.clearText()
                        onSubmit(device.text.toString().trim(), submitted)
                    },
                )
            }
            TextButton(
                text = stringResource(if (paired) CommonStrings.action_done else CommonStrings.action_cancel),
                onClick = {
                    code.clearText()
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private class PairingPreviewStates : PreviewParameterProvider<AssistantNodePairingState> {
    override val values = AssistantNodePairingState.entries.asSequence()
}

@PreviewsDayNight
@Composable
private fun PairingPreview(@PreviewParameter(PairingPreviewStates::class) state: AssistantNodePairingState) = ElementPreview {
    PairingContent(state, onSubmit = { _, _ -> }, onDismiss = {})
}

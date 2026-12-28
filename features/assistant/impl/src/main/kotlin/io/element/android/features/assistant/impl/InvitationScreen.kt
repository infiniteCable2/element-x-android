/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.OperatorConfirmationRequired
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
internal fun InvitationScreen(account: SessionId, links: VerifiedOperatorLinks, openChat: (OperatorTarget) -> Unit, back: () -> Unit) {
    key(account, links) { InvitationContent(account, links, openChat, back) }
}

@Composable
private fun InvitationContent(account: SessionId, links: VerifiedOperatorLinks, openChat: (OperatorTarget) -> Unit, back: () -> Unit) {
    val needsVerification by remember(account, links) {
        links.needsInvitationSessionVerification(account)
    }.collectAsState(false)
    val client = remember(account, links) { EnrollmentClient(links, account) }
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<EnrollmentClient.Preview?>(null) }
    var submitted by remember { mutableStateOf(false) }
    var receipt by remember { mutableStateOf<PersonalReceipt?>(null) }
    var connected by remember { mutableStateOf<InvitationConnectionResult?>(null) }
    var waitingForOwner by remember { mutableStateOf(false) }
    var registered by remember { mutableStateOf(false) }
    var missing by remember { mutableStateOf(false) }
    var invitedRoom by remember { mutableStateOf<RoomId?>(null) }
    var creationRequested by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var verification by remember { mutableStateOf<OperatorTarget?>(null) }
    var resumed by remember { mutableStateOf(false) }

    LaunchedEffect(client) {
        try {
            val previous = client.resume()
            if (previous != null && text.isEmpty() && !busy) {
                text = previous.address.encode()
                if (previous.waitingForJoin) {
                    missing = true
                    creationRequested = true
                    invitedRoom = previous.target.room
                } else {
                    resumed = true
                }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }

    fun request(send: Boolean = false, perform: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = false
        verification = null
        resumed = false
        if (send) submitted = true
        preview = null
        scope.launch {
            try {
                perform()
            } catch (ended: EnrollmentEnded) {
                waitingForOwner = false
                receipt = ended.receipt
            } catch (required: InvitationVerificationRequired) {
                missing = false
                if (submitted) error = true else verification = required.target
            } catch (_: InvitationChatMissing) {
                missing = true
                error = submitted
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (!creationRequested) missing = false
                error = true
            } finally {
                busy = false
            }
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TextButton(onClick = back) { Text(stringResource(R.string.screen_assistant_back)) }
            Text(stringResource(R.string.screen_invitation_title), style = ElementTheme.typography.fontHeadingLgBold)
            ManagementField(R.string.screen_management_user, account.value)
            if (needsVerification) {
                Text(stringResource(R.string.screen_invitation_own_session), style = ElementTheme.typography.fontBodyMdMedium)
            }
            Text(stringResource(R.string.screen_invitation_help))
            OutlinedTextField(
                value = text,
                enabled = !busy && !submitted,
                onValueChange = {
                    client.forgetWaiting()
                    text = it.take(1025)
                    missing = false
                    creationRequested = false
                    verification = null
                    resumed = false
                    invitedRoom = null
                    error = false
                    preview = null
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                label = { Text(stringResource(R.string.screen_invitation_code)) },
            )
            val address = remember(text) { runCatching { InvitationAddress.read(text) }.getOrNull() }
            if (address == null || address.peer == account) {
                if (text.isNotBlank()) Text(stringResource(R.string.screen_invitation_invalid))
                return@Column
            }
            ManagementField(R.string.screen_invitation_peer, address.peer.value)
            ManagementField(R.string.screen_invitation_peer_device, address.device.value)
            val reviewed = preview
            if (busy) {
                CircularProgressIndicator()
                return@Column
            }
            val access = connected
            if (access == InvitationConnectionResult.DeviceConnected) {
                DeviceSetupNotice(connected = true)
                return@Column
            }
            if (access is ChatAccess) {
                Text(stringResource(R.string.screen_invitation_connected))
                ManagementField(R.string.screen_member_agent, access.agentId)
                if (registered) {
                    Text(stringResource(R.string.screen_invitation_registered))
                } else {
                    if (error) Text(stringResource(R.string.screen_invitation_unconfirmed))
                    Button(onClick = {
                        request {
                            client.registerChat(address, access)
                            registered = true
                        }
                    }) { Text(stringResource(R.string.screen_invitation_register)) }
                }
                return@Column
            }
            if (resumed) Text(stringResource(R.string.screen_invitation_return))
            verification?.let { expected ->
                VerificationPrompt(expected.room) {
                    request { openChat(client.forVerification(address, expected)) }
                }
            }
            if (!submitted && missing) {
                if (creationRequested) {
                    invitedRoom?.let { ManagementField(R.string.screen_management_room, it.value) }
                    Text(stringResource(R.string.screen_invitation_wait))
                } else {
                    Text(stringResource(R.string.screen_invitation_no_chat))
                    Button(onClick = {
                        request {
                            creationRequested = true
                            invitedRoom = client.createChat(address)
                        }
                    }) { Text(stringResource(R.string.screen_invitation_create)) }
                }
            }
            val approval = receipt?.takeIf { it.outcome == EnrollmentOutcome.Approved && (it.agentId != null || it.operatorSetup) }
            if (error) {
                val message = when {
                    approval?.operatorSetup == true -> R.string.screen_invitation_device_interrupted
                    approval != null -> R.string.screen_invitation_interrupted
                    submitted -> R.string.screen_invitation_unknown
                    else -> R.string.screen_invitation_unavailable
                }
                Text(stringResource(message))
                if (approval?.operatorSetup == true) {
                    ManagementField(R.string.screen_management_operator, approval.fingerprint)
                } else if (approval != null) {
                    approval.agentId?.let { ManagementField(R.string.screen_member_agent, it) }
                    ManagementField(R.string.screen_management_operator, approval.fingerprint)
                    TextButton(onClick = {
                        request { connected = client.savedAccess(address, approval) }
                    }) { Text(stringResource(R.string.screen_invitation_saved)) }
                }
            }
            if (!error) receipt?.let { result ->
                val message = when (result.outcome) {
                    EnrollmentOutcome.Pending -> R.string.screen_invitation_pending
                    EnrollmentOutcome.Approved -> when {
                        result.operatorSetup -> R.string.screen_invitation_device_approved
                        result.agentId != null -> R.string.screen_invitation_approved
                        else -> R.string.screen_invitation_no_agent
                    }
                    EnrollmentOutcome.Rejected -> R.string.screen_invitation_rejected
                    EnrollmentOutcome.Withdrawn -> R.string.screen_invitation_withdrawn
                }
                Text(stringResource(message))
                result.agentId?.let { ManagementField(R.string.screen_member_agent, it) }
                result.granted.forEach { Text(stringResource(scopeLabel(it))) }
                ManagementField(R.string.screen_management_operator, result.fingerprint)
            }
            approval?.let { approved ->
                if (approved.operatorSetup && waitingForOwner) DeviceSetupNotice(connected = false)
                Button(onClick = {
                    request {
                        try {
                            connected = client.finish(address, approved)
                        } catch (required: OperatorConfirmationRequired) {
                            if (!approved.operatorSetup) throw required
                            waitingForOwner = true
                        }
                    }
                }) {
                    Text(stringResource(if (waitingForOwner) R.string.screen_invitation_device_resume else R.string.screen_invitation_connect))
                }
            }
            if (!submitted && reviewed == null) {
                Button(onClick = {
                    request {
                        preview = client.inspect(address)
                        missing = false
                    }
                }) {
                    Text(stringResource(R.string.screen_invitation_check))
                }
            } else if (reviewed != null) {
                ManagementField(R.string.screen_management_expires, DateFormat.getDateTimeInstance().format(Date(reviewed.offer.expiresAt)))
                reviewed.offer.scopes.forEach { Text(stringResource(scopeLabel(it))) }
                Button(onClick = { request(send = true) { receipt = client.submit(reviewed) } }) {
                    Text(stringResource(R.string.screen_invitation_apply))
                }
            }
            if (receipt?.ended != true) {
                TextButton(onClick = {
                    request {
                        val result = client.status(address).checkedAfter(receipt)
                        submitted = true
                        missing = false
                        if (result.ended) waitingForOwner = false
                        receipt = result
                    }
                }) { Text(stringResource(R.string.screen_invitation_status)) }
            }
            // A missing reply does not prove a rejection. Keep the status check available.
            if (receipt?.ended == true || (submitted && error && receipt == null)) {
                TextButton(onClick = {
                    receipt = null
                    submitted = false
                    text = ""
                    error = false
                    missing = false
                    invitedRoom = null
                    creationRequested = false
                }) { Text(stringResource(R.string.screen_invitation_another)) }
            }
            if (!submitted && reviewed == null && !missing && verification == null) {
                Text(stringResource(R.string.screen_invitation_saved_help))
                TextButton(onClick = {
                    request {
                        connected = client.savedAccess(address)
                        submitted = true
                    }
                }) { Text(stringResource(R.string.screen_invitation_saved)) }
            }
        }
    }
}

@Composable
private fun VerificationPrompt(room: RoomId, openChat: () -> Unit) {
    ManagementField(R.string.screen_management_room, room.value)
    Text(stringResource(R.string.screen_invitation_verify_help))
    Button(onClick = openChat) { Text(stringResource(R.string.screen_invitation_open_chat)) }
}

@PreviewsDayNight
@Composable
private fun VerificationPromptPreview() {
    ElementPreview {
        Column { VerificationPrompt(RoomId("!dm:example.org")) {} }
    }
}

@Composable
private fun DeviceSetupNotice(connected: Boolean) {
    Text(stringResource(if (connected) R.string.screen_invitation_device_connected else R.string.screen_invitation_device_wait))
}

@PreviewsDayNight
@Composable
private fun DeviceSetupNoticePreview() {
    ElementPreview {
        Column {
            DeviceSetupNotice(connected = false)
            DeviceSetupNotice(connected = true)
        }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.assistant.impl

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.qrcode.MatrixLoginCode
import io.element.android.libraries.qrcode.QrCodeImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull

internal class EnrolAccess(val grant: String, val expires: Long)

@Composable
internal fun EnrolEntry(account: SessionId, source: MatrixAccounts, reviewer: Boolean, open: (EnrolAccess) -> Unit) {
    val api = source.enrolments ?: return
    var access by remember(account, source) { mutableStateOf<EnrolAccess?>(null) }
    LaunchedEffect(account, source) {
        try {
            val result = retryMatrixRead { api.inbox(account) } ?: return@LaunchedEffect
            val left = result.expires - SystemClock.elapsedRealtime()
            if (left > 0 && result.reviewer == reviewer) {
                access = EnrolAccess(result.grant, result.expires)
                delay(left)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Access to the list remains independent of account creation.
        } finally {
            access = null
        }
    }
    access?.let { grant ->
        TextButton(onClick = { open(grant) }) {
            Text(stringResource(if (reviewer) R.string.screen_enrol_review else R.string.screen_enrol_title))
        }
    }
}

internal sealed interface EnrolView {
    data object Checking : EnrolView
    data object Unavailable : EnrolView
    data object Unknown : EnrolView
    class Ready(val box: EnrolInbox, val response: EnrolReply?) : EnrolView
}

@Composable
internal fun EnrolScreen(
    account: SessionId,
    source: MatrixAccounts,
    grant: EnrolAccess,
    review: Boolean,
    proposal: LogoutProposal? = null,
    onRequested: () -> Unit = {},
    close: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsState()
    val confirm = rememberMatrixConfirmation()
    val commands = remember(account, grant) { Channel<EnrolCommand?>(Channel.RENDEZVOUS) }
    var view by remember(account, grant) { mutableStateOf<EnrolView>(EnrolView.Checking) }
    BackHandler(onBack = close)
    LaunchedEffect(account, source, grant, lifecycle) {
        val api = source.enrolments ?: return@LaunchedEffect close()
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                source.changes(account).onEach { view = EnrolView.Checking }.collectLatest {
                    observeEnrolment(account, api, grant, review, commands, close, confirm) { view = it }
                }
            } finally {
                view = EnrolView.Checking
            }
        }
    }
    if (state == Lifecycle.State.RESUMED) {
        EnrolContent(view, close, proposal) { command ->
            val accepted = commands.trySend(command).isSuccess
            if (accepted && command != null && proposal != null) onRequested()
            accepted
        }
    }
}

internal suspend fun observeEnrolment(
    account: SessionId,
    api: Enrolments,
    grant: EnrolAccess,
    reviewer: Boolean,
    commands: Channel<EnrolCommand?>,
    close: () -> Unit,
    confirm: MatrixConfirmation = { _, _ -> null },
    display: (EnrolView) -> Unit,
) {
    // The local deadline still applies while offline, waiting for refresh or resuming.
    withTimeoutOrNull(grant.expires - SystemClock.elapsedRealtime()) {
        pollEnrolment(account, api, grant.grant, reviewer, commands, confirm, display)
    }
    display(EnrolView.Checking)
    close()
}

private suspend fun pollEnrolment(
    account: SessionId,
    api: Enrolments,
    grant: String,
    reviewer: Boolean,
    commands: Channel<EnrolCommand?>,
    confirm: MatrixConfirmation,
    display: (EnrolView) -> Unit,
) {
    var command: EnrolCommand? = null
    var reply: EnrolReply? = null
    while (true) {
        val ready = try {
            if (command != null) {
                display(EnrolView.Checking)
                require(command.box.account == account.value && command.box.grant == grant && command.box.reviewer == reviewer)
                reply = api.send(account, command) ?: return
            }
            currentCoroutineContext().ensureActive()
            val box = api.inbox(account) ?: return
            currentCoroutineContext().ensureActive()
            val now = SystemClock.elapsedRealtime()
            if (box.grant != grant || box.reviewer != reviewer || box.expires <= now) return
            reply = reply?.takeIf { it.current(box, now) }
            EnrolView.Ready(box, reply)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val uncertain = command != null
            display(if (uncertain) EnrolView.Unknown else EnrolView.Unavailable)
            reply = null
            command = null
            commands.awaitMatrixRefresh(uncertain)
            continue
        }
        display(ready)
        val expiry = minOf(ready.box.expires, reply?.until ?: Long.MAX_VALUE, reply?.row?.expires ?: Long.MAX_VALUE)
        val wait = minOf(if (reply == null) 12000L else 4000L, expiry - SystemClock.elapsedRealtime())
        val received = withTimeoutOrNull(wait.coerceAtLeast(1)) { Pair(true, commands.receive()) }
        if (received != null || SystemClock.elapsedRealtime() >= expiry) {
            reply = null
            display(EnrolView.Checking)
        }
        // The same collector owns polling and signing. A refresh cannot take
        // the receiver away while the user is in the Android system dialog.
        val selected = received?.second
        command = when {
            selected == null || selected.box !== ready.box -> null
            ready.box.approval != MatrixApproval.Device -> selected
            selected.action != EnrolAction.Issue && selected.action != EnrolAction.Apply -> selected
            else -> {
                val row = requireNotNull(selected.row)
                val operation = MatrixOperation.change(ready.box, row)
                confirm(operation, row.confirmationTitle())?.let { proof ->
                    EnrolCommand(ready.box, selected.action, row, signature = proof)
                }
            }
        }
    }
}

@Composable
internal fun EnrolContent(
    view: EnrolView,
    close: () -> Unit,
    proposal: LogoutProposal? = null,
    trySend: (EnrolCommand?) -> Boolean,
) {
    // The inbox refresh can be in flight while the last checked view is still visible.
    // Never queue a decision for a later review or imply that a dropped tap was sent.
    var missed by remember { mutableStateOf(false) }
    fun send(command: EnrolCommand?): Boolean {
        val accepted = trySend(command)
        missed = command != null && !accepted
        return accepted
    }

    val ready = view as? EnrolView.Ready
    val box = ready?.box
    var name by remember(box?.account, box?.loginDevice, box?.grant) { mutableStateOf("") }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
            Row {
                TextButton(onClick = close) { Text(stringResource(R.string.screen_accounts_close)) }
                if (view != EnrolView.Checking) {
                    TextButton(onClick = { send(null) }) { Text(stringResource(R.string.screen_grant_refresh)) }
                }
            }
            if (missed && ready != null && ready.response == null) {
                Text(stringResource(R.string.screen_enrol_busy))
            }
            if (box == null) {
                val message = when (view) {
                    EnrolView.Unknown -> R.string.screen_enrol_unknown
                    EnrolView.Unavailable -> R.string.screen_accounts_unavailable
                    else -> R.string.screen_accounts_check
                }
                Text(stringResource(message))
                return@Column
            }
            val personal = box.approval == MatrixApproval.Device
            if (proposal != null) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LogoutProposalFields(proposal, box) { send(it) }
                }
                return@Column
            }
            val target = box.address(name)
            val validName = localName.matches(name)
            val blocked = if (validName) box.creationBlock(target) else null
            val recovery = target.takeIf { blocked == CreationBlock.Recovery }
            LazyColumn {
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(if (box.reviewer) R.string.screen_enrol_review else R.string.screen_enrol_title)) },
                        supportingContent = { Text(stringResource(R.string.screen_enrol_scope)) },
                    )
                    if (!box.reviewer) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { if (it.length <= 48) name = it },
                            singleLine = true,
                            label = { Text(stringResource(R.string.screen_enrol_local)) },
                            supportingText = {
                                when (blocked) {
                                    CreationBlock.Busy -> Text(stringResource(R.string.screen_enrol_match_busy, target))
                                    CreationBlock.Existing -> Text(stringResource(R.string.screen_enrol_match_existing, target))
                                    CreationBlock.Recovery -> Text(stringResource(R.string.screen_enrol_match_recovery, target))
                                    null -> Text(if (validName) target else stringResource(R.string.screen_enrol_hint))
                                }
                            },
                        )
                        TextButton(enabled = validName && blocked == null, onClick = {
                            if (send(EnrolCommand(box, EnrolAction.Prepare, name = name))) name = ""
                        }) { Text(stringResource(if (personal) R.string.screen_matrix_prepare else R.string.screen_enrol_prepare)) }
                        if (recovery != null) {
                            Text(stringResource(R.string.screen_return_scope))
                            TextButton(onClick = {
                                if (send(EnrolCommand(box, EnrolAction.Recover, name = recovery))) name = ""
                            }) { Text(stringResource(if (personal) R.string.screen_matrix_recover else R.string.screen_return_request, recovery)) }
                        }
                    } else if (box.rows.isEmpty()) {
                        Text(stringResource(R.string.screen_grant_empty))
                    }
                }
                if (!box.reviewer) {
                    items(box.incompleteSessions, key = { "incomplete:$it" }) { user ->
                        ListItem(
                            headlineContent = { Text(user) },
                            overlineContent = { Text(stringResource(R.string.screen_incomplete_title)) },
                            supportingContent = { Text(stringResource(R.string.screen_incomplete_help)) },
                        )
                    }
                }
                items(box.rows, key = { it.ref }) { row ->
                    ListItem(
                        headlineContent = { Text(row.user) },
                        overlineContent = { Text(stringResource(row.purpose.title())) },
                        supportingContent = {
                            Column {
                                row.targetDevice?.let { Text(stringResource(R.string.screen_logout_device, it)) }
                                val pendingHere = personal && row.state == EnrolState.Pending
                                Text(stringResource(if (pendingHere) R.string.screen_matrix_pending else row.label()))
                                if (pendingHere && row.purpose.requiresApply) Text(stringResource(row.purpose.effect()))
                                if (row.purpose == EnrolPurpose.Logout && row.state == EnrolState.Approved) {
                                    Text(stringResource(row.purpose.effect()))
                                }
                            }
                        },
                    )
                    Row {
                        if (row.state == EnrolState.Pending && box.reviewer) {
                            TextButton(onClick = { send(EnrolCommand(box, EnrolAction.Review, row)) }) {
                                Text(stringResource(R.string.screen_grant_review))
                            }
                        }
                        if (row.state == EnrolState.Pending && personal) {
                            val apply = row.purpose.requiresApply
                            val enabled = if (apply) box.canApply(row) else !row.recovery || row.user in box.recoveryUsers
                            TextButton(enabled = enabled, onClick = {
                                val action = if (apply) EnrolAction.Apply else EnrolAction.Issue
                                send(EnrolCommand(box, action, row))
                            }) { Text(stringResource(row.confirmationTitle())) }
                        } else if (!personal && row.state == EnrolState.Approved && !box.reviewer && row.purpose.requiresApply) {
                            TextButton(enabled = box.canApply(row), onClick = {
                                send(EnrolCommand(box, EnrolAction.Apply, row))
                            }) { Text(stringResource(row.purpose.title())) }
                        } else if (!personal && row.state == EnrolState.Approved && !box.reviewer) {
                            TextButton(enabled = !row.recovery || row.user in box.recoveryUsers, onClick = {
                                send(EnrolCommand(box, EnrolAction.Issue, row))
                            }) {
                                Text(stringResource(if (row.recovery) R.string.screen_return_issue else R.string.screen_enrol_issue))
                            }
                        }
                        if (row.state in setOf(EnrolState.Pending, EnrolState.Approved) || row.progress == "waiting") {
                            TextButton(onClick = { send(EnrolCommand(box, EnrolAction.Cancel, row)) }) {
                                Text(stringResource(if (row.progress == "waiting") R.string.screen_enrol_withdraw else R.string.screen_grant_revoke))
                            }
                        }
                    }
                }
                if (!box.reviewer && box.lockActions.isNotEmpty()) {
                    items(box.lockActions.keys.toList(), key = { "lock:$it" }) { user ->
                        val purpose = box.lockActions.getValue(user)
                        box.logoutDevices[user]?.let { devices ->
                            ListItem(
                                headlineContent = { Text(user) },
                                overlineContent = { Text(stringResource(R.string.screen_logout_title)) },
                                supportingContent = { Text(stringResource(R.string.screen_logout_effect)) },
                            )
                            devices.keys.forEach { device ->
                                TextButton(enabled = !box.busy(user), onClick = {
                                    send(EnrolCommand(box, EnrolAction.Logout, name = user, targetDevice = device))
                                }) { Text(stringResource(if (personal) R.string.screen_matrix_logout else R.string.screen_logout_request, device)) }
                            }
                        }
                        ListItem(
                            headlineContent = { Text(user) },
                            supportingContent = { Text(stringResource(purpose.effect())) },
                        )
                        TextButton(enabled = !box.busy(user), onClick = {
                            send(EnrolCommand(box, purpose.request, name = user))
                        }) {
                            val label = when {
                                personal && purpose == EnrolPurpose.Lock -> R.string.screen_matrix_prepare_lock
                                personal -> R.string.screen_matrix_prepare_unlock
                                purpose == EnrolPurpose.Lock -> R.string.screen_lock_request
                                else -> R.string.screen_unlock_request
                            }
                            Text(stringResource(label))
                        }
                    }
                }
                val remaining = box.recoveryUsers.filterNot { it == recovery }
                if (!box.reviewer && remaining.isNotEmpty()) {
                    item {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.screen_return_title)) },
                            supportingContent = { Text(stringResource(R.string.screen_return_scope)) },
                        )
                    }
                    items(remaining, key = { it }) { user ->
                        TextButton(enabled = !box.busy(user), onClick = { send(EnrolCommand(box, EnrolAction.Recover, name = user)) }) {
                            Text(stringResource(if (personal) R.string.screen_matrix_recover else R.string.screen_return_request, user))
                        }
                    }
                }
            }
        }
    }
    val result = ready?.response ?: return
    val row = ready.box.rows.singleOrNull { it.ref == result.row.ref } ?: return
    // Hide locally even when a refresh is still waiting for a network response.
    val deadline = minOf(result.until, row.expires, ready.box.expires)
    var dismissed by remember(result) { mutableStateOf(false) }
    LaunchedEffect(result, deadline) {
        delay(deadline - SystemClock.elapsedRealtime())
        dismissed = true
    }
    if (dismissed || deadline <= SystemClock.elapsedRealtime()) return
    fun finish(command: EnrolCommand?) {
        if (send(command) || command == null) dismissed = true
    }
    AlertDialog(
        onDismissRequest = { finish(null) },
        title = {
            val title = when {
                result.code != null -> R.string.screen_enrol_code
                row.purpose.requiresApply -> row.purpose.title()
                row.recovery -> R.string.screen_return_confirm
                else -> R.string.screen_enrol_confirm
            }
            Text(stringResource(title))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(row.user)
                row.targetDevice?.let { Text(stringResource(R.string.screen_logout_device, it)) }
                if (result.code == null) {
                    if (missed) Text(stringResource(R.string.screen_enrol_busy))
                    if (row.recovery) Text(stringResource(R.string.screen_return_scope))
                    Text(stringResource(R.string.screen_enrol_requested, ready.box.creator, ready.box.device))
                    if (row.purpose.requiresApply) {
                        Text(stringResource(row.purpose.effect()))
                    } else {
                        Text(stringResource(R.string.screen_enrol_duration, checkNotNull(result.lifetime) / 1000))
                    }
                } else {
                    QrCodeImage(
                        data = MatrixLoginCode.encode(row.user, result.code),
                        modifier = Modifier.size(208.dp),
                        forceMaxBrightness = false,
                    )
                    Text(result.code)
                    Text(stringResource(R.string.screen_enrol_private))
                }
            }
        },
        confirmButton = {
            if (result.code == null) {
                TextButton(onClick = { finish(EnrolCommand(ready.box, EnrolAction.Approve, row, review = result)) }) {
                    val allow = when (row.purpose) {
                        EnrolPurpose.Create -> R.string.screen_enrol_allow
                        EnrolPurpose.Recover -> R.string.screen_return_allow
                        EnrolPurpose.Lock -> R.string.screen_lock_allow
                        EnrolPurpose.Unlock -> R.string.screen_unlock_allow
                        EnrolPurpose.Logout -> R.string.screen_logout_allow
                    }
                    Text(stringResource(allow))
                }
            } else {
                TextButton(onClick = { finish(null) }) { Text(stringResource(R.string.screen_enrol_hide)) }
            }
        },
        dismissButton = {
            if (result.code == null) TextButton(onClick = { finish(null) }) { Text(stringResource(R.string.screen_grant_cancel)) }
        },
    )
}

private fun EnrolRow.confirmationTitle() = when {
    purpose.requiresApply -> purpose.title()
    recovery -> R.string.screen_return_issue
    else -> R.string.screen_enrol_issue
}

private fun EnrolPurpose.title() = when (this) {
    EnrolPurpose.Create -> R.string.screen_new_account
    EnrolPurpose.Recover -> R.string.screen_return_title
    EnrolPurpose.Lock -> R.string.screen_lock_title
    EnrolPurpose.Unlock -> R.string.screen_unlock_title
    EnrolPurpose.Logout -> R.string.screen_logout_title
}

private fun EnrolPurpose.effect() = when (this) {
    EnrolPurpose.Lock -> R.string.screen_lock_effect
    EnrolPurpose.Unlock -> R.string.screen_unlock_effect
    EnrolPurpose.Logout -> R.string.screen_logout_effect
    else -> error("Expected a Matrix lock operation")
}

private fun EnrolRow.label() = when (state) {
    EnrolState.Applied -> when (purpose) {
        EnrolPurpose.Logout -> R.string.screen_logout_done
        EnrolPurpose.Lock -> R.string.screen_lock_done
        EnrolPurpose.Unlock -> R.string.screen_unlock_done
        else -> error("Expected an account change")
    }
    EnrolState.Pending -> R.string.screen_grant_pending
    EnrolState.Approved -> when {
        purpose.requiresApply -> R.string.screen_lock_approved
        recovery -> R.string.screen_return_approved
        else -> R.string.screen_enrol_approved
    }
    EnrolState.Cancelled -> R.string.screen_grant_revoked
    EnrolState.Creating -> when {
        purpose.requiresApply -> R.string.screen_lock_applying
        recovery -> R.string.screen_return_issuing
        else -> R.string.screen_enrol_creating
    }
    EnrolState.Created -> R.string.screen_enrol_created
    EnrolState.Conflict -> if (purpose.requiresApply) R.string.screen_lock_conflict else R.string.screen_enrol_conflict
    EnrolState.Uncertain -> R.string.screen_enrol_unknown
    EnrolState.Issued, EnrolState.Admitted -> when (progress) {
        "device_seen" -> R.string.screen_enrol_seen
        "ambiguous" -> R.string.screen_enrol_ambiguous
        "device_registered" -> R.string.screen_enrol_registered
        "consumed" -> R.string.screen_enrol_consumed
        "expired" -> R.string.screen_enrol_expired
        "waiting" -> R.string.screen_enrol_waiting
        else -> R.string.screen_enrol_unknown
    }
}

@PreviewsDayNight
@Composable
private fun EnrolPreview() {
    val row = EnrolRow("a".repeat(32), "@ava:example.org", EnrolState.Approved, 1000)
    val box = EnrolInbox("@kim:example.org", "A", false, "@kim:example.org", "A", "b".repeat(32), 2000, listOf(row))
    ElementPreview { EnrolContent(EnrolView.Ready(box, null), {}) { true } }
}
@PreviewsDayNight
@Composable
private fun DeviceApprovalPreview() {
    val row = EnrolRow("a".repeat(32), "@ava:example.org", EnrolState.Pending, 1000)
    val box = EnrolInbox(
        "@kim:example.org", "A", false, "@kim:example.org", "A", "b".repeat(32), 2000, listOf(row),
        approval = MatrixApproval.Device,
    )
    ElementPreview { EnrolContent(EnrolView.Ready(box, null), {}) { true } }
}

@PreviewsDayNight
@Composable
private fun AccountLockPreview() {
    val box = EnrolInbox(
        "@kim:example.org", "A", false, "@kim:example.org", "A", "b".repeat(32), 2000, emptyList(),
        lockActions = mapOf("@ava:example.org" to EnrolPurpose.Lock, "@tom:example.org" to EnrolPurpose.Unlock),
        logoutDevices = mapOf("@tom:example.org" to mapOf("PHONE" to "c".repeat(32))),
        incompleteSessions = listOf("@sam:example.org"),
    )
    ElementPreview { EnrolContent(EnrolView.Ready(box, null), {}) { true } }
}

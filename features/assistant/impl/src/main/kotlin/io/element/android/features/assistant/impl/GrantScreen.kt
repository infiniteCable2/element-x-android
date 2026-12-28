/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull

/** A hint for the personal settings page only. Never grants access to the management tab. */
@Composable
fun matrixGrantReviewer(account: SessionId): Boolean? {
    if (LocalInspectionMode.current) return null
    val context = LocalContext.current
    val source = remember(context) { context.bindings<AssistantConsoleBindings>().matrixAccounts() }
    val grants = source.grants ?: return null
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var role by remember(account, lifecycle, source) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(account, lifecycle, source) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                source.changes(account).onEach { role = null }.collectLatest {
                    role = retryMatrixRead { grants.reviewer(account) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                role = null
            } finally {
                role = null
            }
        }
    }
    return role
}

internal sealed interface GrantView {
    data object Loading : GrantView
    data object Unavailable : GrantView
    data object Unknown : GrantView
    class Ready(val inbox: GrantInbox, val review: GrantEntry? = null) : GrantView
}

@Composable
internal fun GrantScreen(account: SessionId, source: MatrixAccounts, close: () -> Unit) {
    var grant by remember(account) { mutableStateOf<EnrolAccess?>(null) }
    var accounts by remember(account) { mutableStateOf(false) }
    if (accounts) return MatrixAccountsScreen(account, source) { accounts = false }
    grant?.let { return EnrolScreen(account, source, it, true) { grant = null } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsState()
    val confirm = rememberMatrixConfirmation()
    val commands = remember(account, source, lifecycle) { Channel<GrantCommand?>(Channel.RENDEZVOUS) }
    var view by remember(account, source, lifecycle) { mutableStateOf<GrantView>(GrantView.Loading) }
    LaunchedEffect(account, source, lifecycle) {
        val grants = source.grants ?: return@LaunchedEffect close()
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                source.changes(account).onEach { view = GrantView.Loading }.collectLatest {
                    observeGrants(account, grants, commands, close, confirm) { view = it }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                close()
            } finally {
                view = GrantView.Loading
            }
        }
    }
    if (state == Lifecycle.State.RESUMED) {
        GrantContent(view, close, accounts = { accounts = true }, enrol = { EnrolEntry(account, source, true) { grant = it } }) { commands.trySend(it) }
    }
}

// Never replay a command. An uncertain change needs an explicit refresh.
internal suspend fun Channel<*>.awaitMatrixRefresh(uncertainChange: Boolean) {
    if (uncertainChange) receive() else withTimeoutOrNull(12_000L) { receive() }
}

internal suspend fun observeGrants(
    account: SessionId,
    source: MatrixGrants,
    commands: Channel<GrantCommand?>,
    close: () -> Unit,
    confirm: MatrixConfirmation = { _, _ -> null },
    display: (GrantView) -> Unit,
) {
    var command: GrantCommand? = null
    while (true) {
        display(GrantView.Loading)
        val ready = try {
            val result = command?.let { source.send(account, it) ?: return close() }
            currentCoroutineContext().ensureActive()
            val inbox = source.inbox(account) ?: return close()
            val review = result?.takeIf { candidate ->
                candidate.confirmation != null && inbox.reviewer &&
                    inbox.entries.any { it.ref == candidate.ref && it.state == GrantState.Pending &&
                        it.device == candidate.device && it.user == candidate.user }
            }
            GrantView.Ready(inbox, review)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val uncertain = command != null
            display(if (uncertain) GrantView.Unknown else GrantView.Unavailable)
            command = null
            commands.awaitMatrixRefresh(uncertain)
            continue
        }
        display(ready)
        val deadline = ready.inbox.entries.minOfOrNull { it.expires } ?: Long.MAX_VALUE
        val wait = minOf(30_000L, deadline - SystemClock.elapsedRealtime())
        val selected = withTimeoutOrNull(wait.coerceAtLeast(1L)) { commands.receive() }
        command = if (selected?.action == GrantAction.Confirm) {
            val entry = selected.target
            if (ready.inbox.approval != MatrixApproval.Device || entry == null || entry !in ready.inbox.entries) {
                null
            } else {
                display(GrantView.Loading)
                val operation = MatrixOperation.read(entry)
                confirm(operation, R.string.screen_matrix_read)?.let { proof ->
                    GrantCommand(GrantAction.Confirm, entry, proof)
                }
            }
        } else {
            selected
        }
    }
}

@Composable
private fun GrantContent(
    view: GrantView,
    close: () -> Unit,
    accounts: () -> Unit = {},
    enrol: @Composable () -> Unit = {},
    send: (GrantCommand?) -> Unit,
) {
    val ready = view as? GrantView.Ready
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row {
                TextButton(onClick = close) { Text(stringResource(R.string.screen_accounts_close)) }
                if (view != GrantView.Loading) {
                    TextButton(onClick = { send(null) }) { Text(stringResource(R.string.screen_grant_refresh)) }
                }
            }
            if (ready == null) {
                ListItem(headlineContent = {
                    val message = when (view) {
                        GrantView.Unknown -> R.string.screen_grant_unknown
                        GrantView.Unavailable -> R.string.screen_accounts_unavailable
                        else -> R.string.screen_accounts_check
                    }
                    Text(stringResource(message))
                })
                return@Column
            }
            val inbox = ready.inbox
            val personal = inbox.approval == MatrixApproval.Device
            ListItem(
                headlineContent = { Text(stringResource(if (inbox.reviewer) R.string.screen_grant_manage else R.string.screen_grant_mine)) },
                supportingContent = { Text(stringResource(if (personal) R.string.screen_matrix_device_scope else R.string.screen_grant_scope)) },
            )
            if (!inbox.reviewer && inbox.entries.none { it.state == GrantState.Pending || it.state == GrantState.Allowed }) {
                TextButton(onClick = { send(GrantCommand(GrantAction.Request)) }) {
                    Text(stringResource(if (personal) R.string.screen_matrix_start else R.string.screen_grant_request))
                }
            }
            if (personal && inbox.entries.any { it.state == GrantState.Allowed }) {
                TextButton(onClick = accounts) { Text(stringResource(R.string.screen_accounts_title)) }
            }
            if (inbox.reviewer && inbox.entries.any { it.state == GrantState.Allowed }) enrol()
            if (inbox.reviewer && inbox.entries.isEmpty()) {
                ListItem(headlineContent = { Text(stringResource(R.string.screen_grant_empty)) })
            }
            LazyColumn {
                items(inbox.entries, key = { it.ref }) { entry ->
                    HorizontalDivider()
                    ListItem(
                        headlineContent = { Text(entry.user) },
                        supportingContent = {
                            Column {
                                Text(stringResource(R.string.screen_grant_device, entry.device))
                                Text(stringResource(when (entry.state) {
                                    GrantState.Pending -> if (personal) R.string.screen_matrix_pending else R.string.screen_grant_pending
                                    GrantState.Allowed -> R.string.screen_grant_active
                                    GrantState.Revoked -> R.string.screen_grant_revoked
                                    GrantState.Rejected -> R.string.screen_grant_rejected
                                }))
                            }
                        },
                    )
                    Row {
                        if (personal && entry.state == GrantState.Pending) {
                            TextButton(onClick = { send(GrantCommand(GrantAction.Confirm, entry)) }) {
                                Text(stringResource(R.string.screen_matrix_read))
                            }
                        }
                        if (entry.state == GrantState.Pending && inbox.reviewer) {
                            TextButton(onClick = { send(GrantCommand(GrantAction.Review, entry)) }) {
                                Text(stringResource(R.string.screen_grant_review))
                            }
                            TextButton(onClick = { send(GrantCommand(GrantAction.Reject, entry)) }) {
                                Text(stringResource(R.string.screen_grant_reject))
                            }
                        } else if (entry.state == GrantState.Pending || entry.state == GrantState.Allowed) {
                            TextButton(onClick = { send(GrantCommand(GrantAction.Revoke, entry)) }) {
                                Text(stringResource(R.string.screen_grant_revoke))
                            }
                        }
                    }
                }
            }
        }
    }
    ready?.review?.let { proposal ->
        AlertDialog(
            onDismissRequest = { send(null) },
            title = { Text(stringResource(R.string.screen_grant_confirm_title)) },
            text = {
                Column {
                    Text(proposal.user)
                    Text(stringResource(R.string.screen_grant_device, proposal.device))
                    Text(stringResource(R.string.screen_grant_duration, checkNotNull(proposal.seconds)))
                }
            },
            confirmButton = {
                TextButton(onClick = { send(GrantCommand(GrantAction.Approve, proposal)) }) {
                    Text(stringResource(R.string.screen_grant_allow))
                }
            },
            dismissButton = {
                TextButton(onClick = { send(null) }) { Text(stringResource(R.string.screen_grant_cancel)) }
            },
        )
    }
}

private class GrantPreviews : PreviewParameterProvider<GrantView> {
    private val pending = GrantEntry("a".repeat(32), "@kim:example.org", "TABLET", GrantState.Pending, 1000)
    private val review = GrantEntry(pending.ref, pending.user, pending.device, pending.state, 1000, "b".repeat(32), 300)
    private val inbox = GrantInbox(true, listOf(pending))
    override val values = sequenceOf(
        GrantView.Loading,
        GrantView.Unknown,
        GrantView.Ready(GrantInbox(false, emptyList())),
        GrantView.Ready(inbox),
        GrantView.Ready(inbox, review),
        GrantView.Ready(GrantInbox(false, listOf(pending), MatrixApproval.Device)),
    )
}

@PreviewsDayNight
@Composable
private fun GrantPreview(@PreviewParameter(GrantPreviews::class) view: GrantView) {
    ElementPreview { GrantContent(view, {}) {} }
}

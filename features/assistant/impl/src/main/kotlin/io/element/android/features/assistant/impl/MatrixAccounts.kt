/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onEach
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** Independent of the OpenClaw operator. A page is fetched only inside the protected console. */
interface MatrixAccounts {
    val enabled: Boolean
    suspend fun binding(account: SessionId): MatrixBinding? = null
    val grants: MatrixGrants? get() = null
    val enrolments: Enrolments? get() = null
    fun changes(account: SessionId): Flow<Unit>
    /** Null denies access. A failed request throws and must not be interpreted as a revocation. */
    suspend fun read(account: SessionId, offset: Int?): Page?

    data class Entry(val id: String, val locked: Boolean, val suspended: Boolean, val deactivated: Boolean)
    data class Page(val validUntil: Long, val accounts: List<Entry>, val more: Boolean)
}

@Composable
fun matrixManagementVisible(account: SessionId): Boolean? {
    if (LocalInspectionMode.current) return false
    val context = LocalContext.current
    val source = remember(context) { context.bindings<AssistantConsoleBindings>().matrixAccounts() }
    if (!source.enabled) return false
    return matrixCheck(account, source, null)?.let { it is MatrixCheck.Allowed }
}

internal sealed interface MatrixCheck {
    class Allowed(val page: MatrixAccounts.Page) : MatrixCheck
    data object Denied : MatrixCheck
    data object Unavailable : MatrixCheck
}

// Only repeat a read. Each attempt resolves the current login and checks the grant again.
internal suspend fun <T> retryMatrixRead(onUnavailable: () -> Unit = {}, read: suspend () -> T): T {
    var failures = 0
    while (true) {
        try {
            return read()
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            if (failure is SSLHandshakeException || failure is SSLPeerUnverifiedException) throw failure
            onUnavailable()
            delay(managementRetryDelay(failures++))
        }
    }
}

private suspend fun MatrixAccounts.observePage(account: SessionId, offset: Int?, show: (MatrixCheck) -> Unit) {
    while (true) {
        val page = try {
            retryMatrixRead(onUnavailable = { show(MatrixCheck.Unavailable) }) { read(account, offset) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            show(MatrixCheck.Unavailable)
            return
        }
        currentCoroutineContext().ensureActive()
        val now = SystemClock.elapsedRealtime()
        if (page == null || page.validUntil <= now) break
        show(MatrixCheck.Allowed(page))
        delay(minOf(page.validUntil - now, 30_000L))
        if (SystemClock.elapsedRealtime() >= page.validUntil) break
    }
    show(MatrixCheck.Denied)
}

// null while checking. Discard, rather than save, access and account data on backgrounding.
@Composable
internal fun matrixCheck(account: SessionId, source: MatrixAccounts, offset: Int?): MatrixCheck? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsState()
    var result by remember(account, source, lifecycle, offset) { mutableStateOf<MatrixCheck?>(null) }
    // Clear before waiting for a cancelled transport to finish closing.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { result = null }
    LaunchedEffect(account, source, lifecycle, offset) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                source.changes(account).onEach { result = null }.collectLatest {
                    source.observePage(account, offset) { result = it }
                }
            } catch (cancelled: CancellationException) {
                result = null
                throw cancelled
            } catch (_: Exception) {
                result = MatrixCheck.Unavailable
            }
        }
    }
    // A refresh may still be waiting for the server when the previous grant expires.
    val allowed = result as? MatrixCheck.Allowed
    LaunchedEffect(allowed) {
        if (allowed != null) {
            delay(allowed.page.validUntil - SystemClock.elapsedRealtime())
            if (result === allowed) result = null
        }
    }
    return result.takeIf { state == Lifecycle.State.RESUMED }
}

@Composable
internal fun MatrixAccountsScreen(account: SessionId, source: MatrixAccounts, close: () -> Unit) {
    var grant by remember(account) { mutableStateOf<EnrolAccess?>(null) }
    grant?.let { return EnrolScreen(account, source, it, false) { grant = null } }
    var offset by remember(account) { mutableStateOf(0) }
    val result = matrixCheck(account, source, offset)
    if (result == MatrixCheck.Denied) {
        LaunchedEffect(account, source) { close() }
        return
    }
    AccountList(result, offset, close, { offset = it }) {
        androidx.compose.runtime.key(result) { EnrolEntry(account, source, false) { grant = it } }
    }
}

@Composable
internal fun AccountList(
    result: MatrixCheck?,
    offset: Int,
    close: () -> Unit,
    goTo: (Int) -> Unit,
    choose: ((String) -> Unit)? = null,
    enrol: @Composable () -> Unit = {},
) {
    val page = (result as? MatrixCheck.Allowed)?.page
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row {
                TextButton(onClick = close) { Text(stringResource(R.string.screen_accounts_close)) }
                if (offset > 0) {
                    TextButton(onClick = { goTo(offset - 40) }) { Text(stringResource(R.string.screen_accounts_previous)) }
                }
                if (page?.more == true) {
                    TextButton(onClick = { goTo(offset + 40) }) { Text(stringResource(R.string.screen_accounts_next)) }
                }
            }
            ListItem(
                headlineContent = { Text(stringResource(R.string.screen_accounts_title)) },
                supportingContent = {
                    Text(stringResource(when {
                        result == null -> R.string.screen_accounts_check
                        page == null -> R.string.screen_accounts_unavailable
                        page.accounts.isEmpty() -> R.string.screen_accounts_empty
                        choose != null -> R.string.screen_member_pick_hint
                        else -> R.string.screen_accounts_read_only
                    }))
                },
            )
            if (page != null) {
                enrol()
                LazyColumn {
                    items(page.accounts, key = { it.id }) { row ->
                        ListItem(
                            modifier = if (choose == null) Modifier else Modifier.clickable { choose(row.id) },
                            headlineContent = { Text(row.id) },
                            supportingContent = {
                                Text(stringResource(when {
                                    row.deactivated -> R.string.screen_accounts_inactive
                                    row.locked -> R.string.screen_accounts_locked
                                    row.suspended -> R.string.screen_accounts_suspended
                                    else -> R.string.screen_accounts_active
                                }))
                            },
                        )
                    }
                }
            }
        }
    }
}

internal class AccountPreviewStates : PreviewParameterProvider<MatrixCheck?> {
    override val values = sequenceOf(
        null,
        MatrixCheck.Unavailable,
        MatrixCheck.Allowed(MatrixAccounts.Page(0, emptyList(), false)),
        MatrixCheck.Allowed(MatrixAccounts.Page(0, listOf(
            MatrixAccounts.Entry("@demo:example.org", locked = false, suspended = false, deactivated = false),
            MatrixAccounts.Entry("@sample:example.org", locked = true, suspended = false, deactivated = false),
        ), true)),
    )
}

@PreviewsDayNight
@Composable
private fun AccountListPreview(@PreviewParameter(AccountPreviewStates::class) state: MatrixCheck?) {
    ElementPreview { AccountList(state, 0, {}, {}) }
}

@PreviewsDayNight
@Composable
private fun MemberPickerPreview(@PreviewParameter(AccountPreviewStates::class) state: MatrixCheck?) {
    ElementPreview { AccountList(state, 0, {}, {}, choose = {}) }
}

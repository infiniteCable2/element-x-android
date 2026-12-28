/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.assistant.impl

import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class MemberDirectory(val account: SessionId, val source: MatrixAccounts) {
    fun candidates(page: MatrixAccounts.Page) = page.copy(accounts = page.accounts.filter {
        it.id != account.value && it.id.substringAfter(':') == account.value.substringAfter(':') &&
            !it.locked && !it.suspended && !it.deactivated
    })
}

// The directory supplies an address only. The gateway still reviews the invitation on its own session.
internal class MemberRecipient(val directory: MemberDirectory) {
    var offset by mutableStateOf<Int?>(null)
    var selected by mutableStateOf<String?>(null)
        private set
    var lost by mutableStateOf(false)
        private set

    fun clear(unavailable: Boolean = false) {
        lost = unavailable
        offset = null
        selected = null
    }

    fun select(id: String) {
        selected = id
        lost = false
    }

    suspend fun confirm(id: String): Boolean {
        val page = offset ?: return false
        if (selected != id) return false
        val current = try {
            directory.source.read(directory.account, page)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (page != offset || selected != id) return false
        if (current != null && current.validUntil > SystemClock.elapsedRealtime() &&
            directory.candidates(current).accounts.singleOrNull { it.id == id } != null
        ) return true
        clear(unavailable = true)
        return false
    }
}

@Composable
internal fun MemberPicker(recipient: MemberRecipient, onPick: () -> Unit): String? {
    val directory = recipient.directory
    val offset = recipient.offset
    val result = matrixCheck(directory.account, directory.source, offset)
    val page = (result as? MatrixCheck.Allowed)?.page?.let(directory::candidates)
    if (offset == null) {
        if (recipient.lost) Text(stringResource(R.string.screen_member_lost))
        if (page != null) {
            TextButton(onClick = { recipient.offset = 0 }) { Text(stringResource(R.string.screen_member_pick)) }
        }
        return null
    }
    val id = recipient.selected
    if (id != null) {
        if (page == null || page.accounts.none { it.id == id }) {
            LaunchedEffect(recipient, id) { recipient.clear(unavailable = true) }
            return null
        }
        TextButton(onClick = { recipient.clear() }) { Text(stringResource(R.string.screen_member_change)) }
        return id
    }
    if (result == MatrixCheck.Denied) {
        LaunchedEffect(recipient) { recipient.clear(unavailable = true) }
        return null
    }
    val close = { recipient.clear() }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)) {
        AccountList(
            result = if (page == null) result else MatrixCheck.Allowed(page),
            offset = offset,
            close = close,
            goTo = { recipient.offset = it },
            choose = { chosen ->
                if (page != null && page.validUntil > SystemClock.elapsedRealtime()) {
                    onPick()
                    recipient.select(chosen)
                }
            },
        )
    }
    return null
}

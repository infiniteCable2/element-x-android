/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.annotation.StringRes
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.element.android.features.assistant.api.AssistantOperatorSession

// A pending check holds no session, plan or credential. Read with a fresh confirmation.
internal abstract class ManagementCheck(
    session: AssistantOperatorSession,
    private val method: String,
    @StringRes val label: Int,
    @StringRes val unavailable: Int,
) {
    private val operator = checkNotNull(session.operatorId?.takeIf { it.isNotBlank() })
    private val account = checkNotNull(session.channelAccountId?.takeIf { it.isNotBlank() })

    fun canRead(methods: Set<String>) = method in methods

    @StringRes
    suspend fun read(session: AssistantOperatorSession): Int {
        check(operator == session.operatorId && account == session.channelAccountId && canRead(session.methods))
        return compare(session)
    }

    @StringRes
    protected abstract suspend fun compare(session: AssistantOperatorSession): Int
}

@Composable
internal fun ManagementRecheck(pending: ManagementCheck, methods: Set<String>, read: () -> Unit) {
    if (pending.canRead(methods)) {
        Button(onClick = read) { Text(stringResource(pending.label)) }
    } else {
        Text(stringResource(pending.unavailable))
    }
}

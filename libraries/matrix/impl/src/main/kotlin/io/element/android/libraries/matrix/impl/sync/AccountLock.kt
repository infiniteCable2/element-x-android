/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.impl.sync

import io.element.android.libraries.core.extensions.runCatchingExceptions
import io.element.android.libraries.matrix.api.sync.SyncState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.ErrorKind
import kotlin.time.Duration.Companion.seconds

// Sync exposes no error kind. Reading our own presence uses the authenticated SDK client;
// the presence value itself is irrelevant. Running can recur between two rejected syncs.
internal fun StateFlow<SyncState>.observeAccountLock(checkOwnPresence: suspend () -> Unit): Flow<Boolean> = flow {
    collect { state ->
        if (state != SyncState.Offline && state != SyncState.Error) return@collect
        do {
            val error = withTimeoutOrNull(4.seconds) {
                runCatchingExceptions { checkOwnPresence() }.exceptionOrNull()
            }
            val locked = error is ClientException.MatrixApi && error.kind == ErrorKind.UserLocked
            emit(locked)
            delay(if (locked) 5.seconds else 30.seconds)
        } while (locked && value != SyncState.Terminated && value != SyncState.Idle)
        emit(false)
    }
}.distinctUntilChanged()

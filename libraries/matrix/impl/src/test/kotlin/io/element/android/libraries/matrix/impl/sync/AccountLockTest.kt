/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.impl.sync

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.sync.SyncState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.ErrorKind
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AccountLockTest {
    private fun failure(kind: ErrorKind) = ClientException.MatrixApi(kind, "test", "M_USER_LOCKED", "")

    @Test
    fun onlyTypedLockCountsAndARunningRetryDoesNotClearIt() = runTest {
        val sync = MutableStateFlow(SyncState.Running)
        val seen = mutableListOf<Boolean>()
        var checks = 0
        sync.observeAccountLock {
            if (++checks < 3) throw failure(ErrorKind.UserLocked)
        }.onEach { seen.add(it) }.launchIn(backgroundScope)
        runCurrent()
        assertThat(checks).isEqualTo(0)
        sync.value = SyncState.Offline
        runCurrent()
        sync.value = SyncState.Running
        advanceTimeBy(9_999)
        assertThat(seen).containsExactly(true)
        advanceTimeBy(2)
        assertThat(seen).containsExactly(true, false).inOrder()
        assertThat(checks).isEqualTo(3)
    }

    @Test
    fun unrelatedFailuresAndSuccessfulReadsNeverShowALock() = runTest {
        val errors = listOf(null, IOException("M_USER_LOCKED"), failure(ErrorKind.Forbidden), failure(ErrorKind.UnknownToken(false)))
        for (error in errors) {
            val seen = mutableListOf<Boolean>()
            val sync = MutableStateFlow(SyncState.Error)
            var checks = 0
            val job = sync.observeAccountLock {
                checks++
                if (error != null) throw error
            }.onEach { seen.add(it) }.launchIn(backgroundScope)
            repeat(10) {
                runCurrent()
                sync.value = SyncState.Running
                runCurrent()
                sync.value = SyncState.Offline
                advanceTimeBy(500)
            }
            assertThat(checks).isEqualTo(1)
            assertThat(seen).containsExactly(false)
            job.cancel()
        }
    }

    @Test
    fun timeoutClearsLockAndCancellingStopsTheProbe() = runTest {
        val sync = MutableStateFlow(SyncState.Offline)
        var calls = 0
        val seen = mutableListOf<Boolean>()
        val job = sync.observeAccountLock {
            if (++calls == 1) throw failure(ErrorKind.UserLocked)
            awaitCancellation()
        }.onEach { seen.add(it) }.launchIn(backgroundScope)
        advanceTimeBy(9_001)
        assertThat(seen).containsExactly(true, false).inOrder()
        job.cancel()
        sync.value = SyncState.Error
        advanceTimeBy(90_000)
        assertThat(calls).isEqualTo(2)
    }
}

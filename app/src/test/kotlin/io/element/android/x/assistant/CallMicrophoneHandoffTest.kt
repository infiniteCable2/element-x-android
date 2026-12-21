/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Test

class CallMicrophoneHandoffTest {
    @Test
    fun applicationWideExclusionAndRedial() = runTest {
        val handoff = CallMicrophoneHandoff()
        var released = false
        val reader = async<Boolean>(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                released = true
            }
        }
        assertThat(handoff.register(reader)).isTrue()
        val first = checkNotNull(handoff.acquire())
        assertThat(released).isTrue()
        handoff.unregister(reader)
        val pending = CompletableDeferred<Boolean>()
        assertThat(handoff.register(pending)).isFalse()
        assertThat(handoff.acquire()).isNull()
        first.close()
        val next = checkNotNull(handoff.acquire())
        first.close()
        assertThat(handoff.inCall).isTrue()
        next.close()
        assertThat(handoff.register(pending)).isTrue()
        handoff.unregister(pending)
        pending.cancel()
    }
}

/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.callnative.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.ElementCallData
import io.element.android.call.api.ElementCallEndReason
import io.element.android.call.api.rtc.MatrixRtcCallIntent
import io.element.android.call.api.rtc.id.RoomId
import io.element.android.features.call.api.CurrentCall
import io.element.android.features.call.test.FakeCurrentCallTracker
import io.element.android.features.call.test.FakeRingingCallTracker
import io.element.android.libraries.matrix.test.A_ROOM_ID
import io.element.android.libraries.matrix.test.A_SESSION_ID
import io.element.android.services.appnavstate.test.FakeAppForegroundStateService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ElementXCallLifecycleListenerTest {
    @Test
    fun `a started call is reported as the current call, and cleared when it ends`() = runTest {
        val currentCallTracker = FakeCurrentCallTracker()
        val listener = createListener(currentCallTracker = currentCallTracker)

        listener.onCallStarted(A_CALL)
        listener.onCallEnded(A_CALL, ElementCallEndReason.LEFT)

        assertThat(currentCallTracker.calls).containsExactly(
            CurrentCall.RoomCall(A_ROOM_ID),
            CurrentCall.None,
        ).inOrder()
    }

    @Test
    fun `the app is in a call from start to end, so the sync keeps running in the background`() = runTest {
        val appForegroundStateService = FakeAppForegroundStateService()
        val listener = createListener(appForegroundStateService = appForegroundStateService)

        listener.onCallStarted(A_CALL)
        assertThat(appForegroundStateService.isInCall.value).isTrue()

        listener.onCallEnded(A_CALL, ElementCallEndReason.LEFT)
        assertThat(appForegroundStateService.isInCall.value).isFalse()
    }

    @Test
    fun `joining a call stops the ring`() = runTest {
        val ringingCallTracker = FakeRingingCallTracker()
        val listener = createListener(ringingCallTracker = ringingCallTracker)

        listener.onCallStarted(A_CALL)
        listener.onCallJoined(A_CALL)
        runCurrent()

        assertThat(ringingCallTracker.joined.map { it.roomId }).containsExactly(A_ROOM_ID)
        assertThat(ringingCallTracker.ended).isEmpty()
    }

    @Test
    fun `ending a call tells the ringing side, and survives a call that never had data`() = runTest {
        val ringingCallTracker = FakeRingingCallTracker()
        val currentCallTracker = FakeCurrentCallTracker()
        val listener = createListener(
            currentCallTracker = currentCallTracker,
            ringingCallTracker = ringingCallTracker,
        )

        listener.onCallEnded(null, ElementCallEndReason.LEFT)
        runCurrent()

        // The current call is always cleared; only the ring needs to know which call it was.
        assertThat(currentCallTracker.calls).containsExactly(CurrentCall.None)
        assertThat(ringingCallTracker.ended).isEmpty()
    }

    @Test
    fun `a late end from the previous call keeps the new call active`() = runTest {
        val currentCallTracker = FakeCurrentCallTracker()
        val foregroundState = FakeAppForegroundStateService()
        val listener = createListener(currentCallTracker = currentCallTracker, appForegroundStateService = foregroundState)
        val nextCall = A_CALL.copy()

        listener.onCallStarted(A_CALL)
        listener.onCallStarted(nextCall)
        listener.onCallEnded(A_CALL, ElementCallEndReason.LEFT)

        assertThat(currentCallTracker.calls).containsExactly(CurrentCall.RoomCall(A_ROOM_ID), CurrentCall.RoomCall(A_ROOM_ID))
        assertThat(foregroundState.isInCall.value).isTrue()
        listener.onCallEnded(nextCall, ElementCallEndReason.LEFT)
        assertThat(foregroundState.isInCall.value).isFalse()
    }

    @Test
    fun `a late native join or end cannot take ownership back from a redial`() = runTest {
        val rings = FakeRingingCallTracker()
        val listener = createListener(ringingCallTracker = rings)
        val next = A_CALL.copy()
        listener.onCallStarted(A_CALL)
        listener.onCallStarted(next)
        listener.onCallJoined(next)
        listener.onCallJoined(A_CALL)
        listener.onCallEnded(A_CALL, ElementCallEndReason.LEFT)
        runCurrent()
        assertThat(rings.joined.single().attempt.isEnded).isFalse()
        assertThat(rings.ended.single().attempt.isEnded).isTrue()
        listener.onCallEnded(next, ElementCallEndReason.LEFT)
        runCurrent()
        assertThat(rings.ended.last()).isSameInstanceAs(rings.joined.single())
    }

    private fun TestScope.createListener(
        currentCallTracker: FakeCurrentCallTracker = FakeCurrentCallTracker(),
        ringingCallTracker: FakeRingingCallTracker = FakeRingingCallTracker(),
        appForegroundStateService: FakeAppForegroundStateService = FakeAppForegroundStateService(),
    ) = ElementXCallLifecycleListener(
        sessionId = A_SESSION_ID,
        currentCallTracker = currentCallTracker,
        ringingCallTracker = ringingCallTracker,
        sessionCoroutineScope = this,
        appForegroundStateService = appForegroundStateService,
    )

    private companion object {
        val A_CALL = ElementCallData(roomId = RoomId(A_ROOM_ID.value), intent = MatrixRtcCallIntent.AUDIO, isStartingCall = true, isDm = false)
    }
}

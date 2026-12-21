/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.callnative.impl

import io.element.android.call.api.ElementCallData
import io.element.android.call.api.ElementCallEndReason
import io.element.android.call.api.ElementCallLifecycleListener
import io.element.android.call.api.rtc.MatrixRtcCallIntent
import io.element.android.features.call.api.CallData
import io.element.android.features.call.api.CurrentCall
import io.element.android.features.call.api.CurrentCallTracker
import io.element.android.features.call.api.RingingCallTracker
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.services.appnavstate.api.AppForegroundStateService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Reports a native call back to the parts of Element X that already track calls.
 *
 * The library knows it is in a call; Element X's room list, timeline and ringing machinery each
 * already know how to react to one. This joins the two, so that a native call looks like any other
 * call to the rest of the app rather than needing every reader to learn about it.
 */
class ElementXCallLifecycleListener(
    private val sessionId: SessionId,
    private val currentCallTracker: CurrentCallTracker,
    private val ringingCallTracker: RingingCallTracker,
    private val sessionCoroutineScope: CoroutineScope,
    private val appForegroundStateService: AppForegroundStateService,
) : ElementCallLifecycleListener {
    override val isAppInForeground: Flow<Boolean> = appForegroundStateService.isInForeground

    private var activeCall: ElementCallData? = null
    private var owner: CallData? = null

    @Synchronized
    override fun onCallStarted(callData: ElementCallData) {
        if (activeCall === callData) return
        val previous = owner
        activeCall = callData
        owner = callData.toCallData()
        if (previous != null && previous.attempt.end()) {
            sessionCoroutineScope.launch { ringingCallTracker.onCallEnded(previous) }
        }
        currentCallTracker.onCallStarted(CurrentCall.RoomCall(callData.roomId()), checkNotNull(owner).attempt)
        // Keeps the sync running with the app in the background: the call's membership, its to-device media keys
        // and the client's offline state all come through it, and SyncOrchestrator stops it otherwise.
        appForegroundStateService.updateIsInCallState(true)
    }

    @Synchronized
    override fun onCallJoined(callData: ElementCallData) {
        if (activeCall !== callData) return
        val joined = owner ?: return
        sessionCoroutineScope.launch {
            if (!joined.attempt.isEnded) ringingCallTracker.onCallJoined(joined)
        }
    }

    @Synchronized
    override fun onCallEnded(callData: ElementCallData?, reason: ElementCallEndReason) {
        if (activeCall !== callData) return
        Timber.i("Native call ended: $reason")
        val ended = owner
        activeCall = null
        owner = null
        if (currentCallTracker.onCallEnded(ended?.attempt)) appForegroundStateService.updateIsInCallState(false)
        if (ended != null && ended.attempt.end()) {
            sessionCoroutineScope.launch { ringingCallTracker.onCallEnded(ended) }
        }
    }

    private fun ElementCallData.roomId() = RoomId(roomId.value)

    private fun ElementCallData.toCallData() = CallData(
        sessionId = sessionId,
        roomId = roomId(),
        isAudioCall = intent == MatrixRtcCallIntent.AUDIO,
    )
}

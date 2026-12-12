/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import io.element.android.call.api.ElementCallData
import io.element.android.call.api.audio.OpeningMicrophoneBuffer
import io.element.android.call.api.rtc.MatrixRtcCallIntent
import io.element.android.call.api.rtc.id.RoomId
import io.element.android.features.callnative.impl.AssistantOpeningAudioCommand
import io.element.android.features.callnative.impl.AssistantOpeningCapture
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun createAssistantCallAudio(roomId: RoomId, allowOpeningCapture: Boolean): AssistantCallAudio {
    val buffer = if (allowOpeningCapture) OpeningMicrophoneBuffer() else null
    val data = ElementCallData(
        roomId = roomId,
        intent = MatrixRtcCallIntent.AUDIO,
        isStartingCall = true,
        isDm = true,
        openingMicrophone = buffer,
    )
    return AssistantCallAudio(
        callData = data,
        openingCapture = buffer?.let(::NativeOpeningCapture),
        openingMicrophoneReady = buffer?.state?.map { it == OpeningMicrophoneBuffer.State.Capturing }?.distinctUntilChanged(),
    )
}

private class NativeOpeningCapture(private val buffer: OpeningMicrophoneBuffer) : AssistantOpeningCapture {
    override val status: AssistantOpeningCapture.Status
        get() = when (buffer.state.value) {
            OpeningMicrophoneBuffer.State.Waiting, OpeningMicrophoneBuffer.State.Capturing -> AssistantOpeningCapture.Status.Buffering
            OpeningMicrophoneBuffer.State.Overflow, OpeningMicrophoneBuffer.State.Muted, OpeningMicrophoneBuffer.State.Live ->
                AssistantOpeningCapture.Status.DiscardRequired
            OpeningMicrophoneBuffer.State.Closed -> AssistantOpeningCapture.Status.Closed
        }

    override fun nextBatch() = buffer.nextBatch()?.toAppend()
    override fun retryBatch(startSample: Long) = buffer.retryBatch(startSample)?.toAppend()
    override fun acknowledge(endSample: Long): Boolean = buffer.acknowledge(endSample, switchWhenCaughtUp = false) != null
    // Fifty 10 ms frames fit in one send window and leave room for retries in Talk's live buffer.
    override fun sealOpeningAudio() = buffer.sealOpeningAudio(maxPendingFrames = 50)
    override fun startLiveIfCaughtUp(): Long? = buffer.startLiveIfCaughtUp()
    override fun discardOpeningAudio() = buffer.discardOpeningAudio()
}

private fun OpeningMicrophoneBuffer.Batch.toAppend() = AssistantOpeningAudioCommand.Append(startSample, endSample, pcm)

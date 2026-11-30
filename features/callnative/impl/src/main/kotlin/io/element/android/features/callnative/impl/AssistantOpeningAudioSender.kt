/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.callnative.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The RTC owner keeps only the outstanding microphone frames and switches its live track atomically. */
interface AssistantOpeningCapture {
    enum class Status { Buffering, DiscardRequired, Closed }

    val status: Status
    fun nextBatch(): AssistantOpeningAudioCommand.Append?
    fun retryBatch(startSample: Long): AssistantOpeningAudioCommand.Append?
    fun acknowledge(endSample: Long): Boolean
    fun sealOpeningAudio()
    fun startLiveIfCaughtUp(): Long?
    fun discardOpeningAudio()
}

enum class AssistantOpeningAudioResult { Transferred, LiveOnly, Failed }

/** Relays the first capture over the one authenticated Matrix device for this attempt. */
object AssistantOpeningAudioSender {
    private val tick = 40.milliseconds
    private const val retryTicks = 12
    private const val maxOutstandingBatches = 16

    suspend fun run(attempt: AssistantVoiceAttempt, capture: AssistantOpeningCapture): AssistantOpeningAudioResult {
        val media = attempt.openingAudio ?: return releaseLiveOnly(capture)
        val negotiation = withTimeoutOrNull(30.seconds) {
            while (attempt.readyPeers.value.isEmpty() && capture.status != AssistantOpeningCapture.Status.Closed) delay(tick)
            if (capture.status == AssistantOpeningCapture.Status.Closed) return@withTimeoutOrNull false
            true
        }
        if (negotiation != true) return AssistantOpeningAudioResult.Failed
        val offer = media.state.value?.offer ?: return releaseLiveOnly(capture)
        return withTimeoutOrNull(12.seconds) {
            // Leave time to discard an unconfirmed prefix before the handoff deadline.
            val transfer = withTimeoutOrNull(9.seconds) {
                if (exchange(media, offer, AssistantOpeningAudioCommand.Probe) { it.verified }) {
                    transferOpeningAudio(media, offer, capture)
                } else {
                    OpeningTransfer.Failed
                }
            }
            when (transfer) {
                is OpeningTransfer.Live -> {
                    val start = transfer.startSample
                    val handedOff = exchange(media, offer, AssistantOpeningAudioCommand.Live(start)) {
                        it.handoff == AssistantOpeningAudioHandoff.Live(start)
                    }
                    if (handedOff) AssistantOpeningAudioResult.Transferred else AssistantOpeningAudioResult.Failed
                }
                null, OpeningTransfer.Discard -> discardBeforeHandoff(media, offer, capture)
                OpeningTransfer.Failed -> AssistantOpeningAudioResult.Failed
            }
        } ?: AssistantOpeningAudioResult.Failed
    }

    private suspend fun transferOpeningAudio(
        media: AssistantVoiceOpeningAudio,
        offer: AssistantOpeningAudioOffer,
        capture: AssistantOpeningCapture,
    ): OpeningTransfer = coroutineScope {
        val pending = linkedMapOf<Long, PendingBatch>()
        var confirmed = 0L
        var iteration = 0
        try {
            while (capture.status == AssistantOpeningCapture.Status.Buffering) {
                val state = media.state.value?.takeIf { it.offer == offer && it.verified } ?: return@coroutineScope OpeningTransfer.Failed
                if (state.acknowledgedSample > confirmed) {
                    if (!capture.acknowledge(state.acknowledgedSample)) {
                        if (capture.status == AssistantOpeningCapture.Status.DiscardRequired) break
                        return@coroutineScope OpeningTransfer.Failed
                    }
                    confirmed = state.acknowledgedSample
                    pending.entries.removeAll { (_, batch) ->
                        (batch.endSample <= confirmed).also { if (it) batch.delivery.cancel() }
                    }
                }
                capture.sealOpeningAudio()
                capture.startLiveIfCaughtUp()?.let { start ->
                    return@coroutineScope OpeningTransfer.Live(start)
                }

                pending.entries.forEach { (start, previous) ->
                    if (previous.delivery.isCompleted && iteration - previous.iteration >= retryTicks) {
                        capture.retryBatch(start)?.let { previous.replaceWith(deliver(media, offer, it), iteration) }
                    }
                }
                while (pending.size < maxOutstandingBatches) {
                    val next = capture.nextBatch() ?: break
                    pending[next.startSample] = PendingBatch(next.endSample, deliver(media, offer, next), iteration)
                }
                delay(tick)
                iteration++
            }
            if (capture.status == AssistantOpeningCapture.Status.DiscardRequired) OpeningTransfer.Discard else OpeningTransfer.Failed
        } finally {
            pending.values.forEach { it.delivery.cancel() }
        }
    }

    private suspend fun discardBeforeHandoff(
        media: AssistantVoiceOpeningAudio,
        offer: AssistantOpeningAudioOffer,
        capture: AssistantOpeningCapture,
    ): AssistantOpeningAudioResult {
        if (capture.status == AssistantOpeningCapture.Status.Closed ||
            media.state.value?.let { it.offer == offer && it.verified } != true
        ) return AssistantOpeningAudioResult.Failed
        val discarded = exchange(media, offer, AssistantOpeningAudioCommand.Discard) {
            it.handoff == AssistantOpeningAudioHandoff.Discarded
        }
        return if (discarded) releaseLiveOnly(capture) else AssistantOpeningAudioResult.Failed
    }

    private suspend fun exchange(
        media: AssistantVoiceOpeningAudio,
        offer: AssistantOpeningAudioOffer,
        command: AssistantOpeningAudioCommand,
        confirmed: (AssistantOpeningAudioState) -> Boolean,
    ): Boolean {
        while (true) {
            val current = media.state.value?.takeIf { it.offer == offer } ?: return false
            if (confirmed(current)) return true
            trySend(media, offer, command)
            repeat(retryTicks) {
                val state = media.state.value?.takeIf { it.offer == offer } ?: return false
                if (confirmed(state)) return true
                delay(tick)
            }
        }
    }

    private fun CoroutineScope.deliver(
        media: AssistantVoiceOpeningAudio,
        offer: AssistantOpeningAudioOffer,
        batch: AssistantOpeningAudioCommand.Append,
    ) = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            trySend(media, offer, batch)
        } finally {
            batch.pcm.fill(0)
        }
    }

    private suspend fun trySend(
        media: AssistantVoiceOpeningAudio,
        offer: AssistantOpeningAudioOffer,
        command: AssistantOpeningAudioCommand,
    ) {
        try {
            media.send(offer, command)
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            // Only an authenticated receipt advances the capture. Retry within its deadline.
        }
    }

    private fun releaseLiveOnly(capture: AssistantOpeningCapture): AssistantOpeningAudioResult {
        if (capture.status == AssistantOpeningCapture.Status.Closed) return AssistantOpeningAudioResult.Failed
        capture.discardOpeningAudio()
        return AssistantOpeningAudioResult.LiveOnly
    }

    private data class PendingBatch(val endSample: Long, var delivery: Job, var iteration: Int) {
        fun replaceWith(next: Job, sentAt: Int) {
            delivery = next
            iteration = sentAt
        }
    }

    private sealed interface OpeningTransfer {
        data class Live(val startSample: Long) : OpeningTransfer
        data object Discard : OpeningTransfer
        data object Failed : OpeningTransfer
    }
}

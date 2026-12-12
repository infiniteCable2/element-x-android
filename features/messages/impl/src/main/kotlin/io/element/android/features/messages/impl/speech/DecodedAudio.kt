/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.messages.impl.speech

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal data class PcmFormat(val rate: Int, val channels: Int, val encoding: Int)

// RecognitionService expects raw PCM rather than a Matrix Ogg/Opus or AAC container.
internal suspend fun <T> withDecodedAudio(
    source: String,
    consume: suspend (PcmFormat, suspend () -> ByteArray?) -> T,
): T = coroutineScope {
    // At most two decoded buffers ahead. A short read, retry, or cancellation never leaves a PCM recording on disk.
    val chunks = Channel<Pair<PcmFormat, ByteArray>>(2)
    val producer = launch {
        try {
            decodeAudio(source) { format, bytes -> chunks.send(format to bytes) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            chunks.close(TranscriptMediaFailure(io.element.android.features.messages.impl.R.string.screen_room_transcript_audio_track))
        } finally {
            chunks.close()
        }
    }
    try {
        val first = chunks.receive()
        var initial: ByteArray? = first.second
        consume(first.first) {
            initial?.also { initial = null } ?: chunks.receiveCatching().let { result ->
                result.exceptionOrNull()?.let { throw it }
                result.getOrNull()?.second
            }
        }
    } finally {
        producer.cancel()
    }
}

private suspend fun decodeAudio(source: String, emit: suspend (PcmFormat, ByteArray) -> Unit) {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(source)
        val track = (0 until extractor.trackCount).first { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val decoder = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            run {
                var inputEnded = false
                var outputEnded = false
                var pcm: PcmFormat? = null
                val info = MediaCodec.BufferInfo()
                while (!outputEnded) {
                    currentCoroutineContext().ensureActive()
                    if (!inputEnded) {
                        val index = decoder.dequeueInputBuffer(10_000)
                        if (index >= 0) {
                            val size = extractor.readSampleData(requireNotNull(decoder.getInputBuffer(index)), 0)
                            inputEnded = size < 0
                            if (inputEnded) {
                                decoder.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            } else {
                                decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val index = decoder.dequeueOutputBuffer(info, 10_000)
                    if (index >= 0) {
                        var block: ByteArray? = null
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val decoded = decoder.getOutputFormat(index)
                            val next = PcmFormat(
                                rate = decoded.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                                channels = decoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                                encoding = if (decoded.containsKey(MediaFormat.KEY_PCM_ENCODING)) decoded.getInteger(MediaFormat.KEY_PCM_ENCODING)
                                else AudioFormat.ENCODING_PCM_16BIT,
                            )
                            require(pcm == null || pcm == next)
                            pcm = next
                            val buffer = requireNotNull(decoder.getOutputBuffer(index))
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            block = ByteArray(info.size).also { buffer.get(it) }
                        }
                        decoder.releaseOutputBuffer(index, false)
                        block?.let { emit(requireNotNull(pcm), it) }
                        outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
                requireNotNull(pcm)
            }
        } finally {
            decoder.release()
        }
    } finally {
        extractor.release()
    }
}

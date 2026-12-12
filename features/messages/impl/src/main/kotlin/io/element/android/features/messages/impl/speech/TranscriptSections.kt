// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import android.media.AudioFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

internal data class FileTranscript(val text: String, val complete: Boolean)

internal class FileRecognitionFailure(val code: Int? = null) : Exception()

/** Present one bounded utterance to the recognizer at a time. Some services end a file request at its first pause. */
internal suspend fun transcribeSections(
    pcm: File,
    format: PcmFormat,
    gapAt: (seconds: Long) -> String,
    maxSectionSeconds: Int = 12,
    recognize: suspend (File, Boolean) -> String?,
): FileTranscript {
    return pcm.inputStream().buffered().use { input ->
        transcribeStream(requireNotNull(pcm.parentFile), format, gapAt, maxSectionSeconds, {
            val bytes = ByteArray(16384)
            val read = input.read(bytes)
            if (read < 0) null else bytes.copyOf(read)
        }, recognize)
    }
}

internal suspend fun transcribeStream(
    directory: File,
    format: PcmFormat,
    gapAt: (seconds: Long) -> String,
    maxSectionSeconds: Int = 12,
    next: suspend () -> ByteArray?,
    recognize: suspend (File, Boolean) -> String?,
): FileTranscript {
    val sampleBytes = when (format.encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
        else -> error("Unsupported PCM encoding")
    }
    val frameBytes = sampleBytes * format.channels
    require(format.rate > 0 && frameBytes > 0)
    val window = ByteArray(maxOf(1, format.rate / 50) * frameBytes)
    val texts = mutableListOf<String>()
    var hasWords = false
    var complete = true
    var framesRead = 0L
    val section = File.createTempFile("utterance-", ".pcm", directory)
    try {
        run {
            var block = ByteArray(0)
            var offset = 0
            var eof = false
            while (!eof) {
                var samples = 0L
                var quietSamples = 0L
                var hasSignal = false
                var quietOnly = true
                section.outputStream().buffered().use { output ->
                    do {
                        currentCoroutineContext().ensureActive()
                        var count = 0
                        while (count < window.size) {
                            if (offset == block.size) {
                                val incoming = next()
                                if (incoming == null) {
                                    eof = true
                                    break
                                }
                                block = incoming
                                offset = 0
                            }
                            val read = minOf(window.size - count, block.size - offset)
                            block.copyInto(window, count, offset, offset + read)
                            offset += read
                            count += read
                        }
                        require(count % frameBytes == 0)
                        if (count == 0) break
                        val peak = peakLevel(window, count, format.encoding)
                        hasSignal = hasSignal || peak > 0.0
                        quietOnly = quietOnly && peak < 0.012
                        output.write(window, 0, count)
                        samples += count / frameBytes
                        quietSamples = if (peak < 0.012) quietSamples + count / frameBytes else 0
                        // Split at pauses or, for continuous speech, at a bounded recognizer input length.
                    } while (!eof && samples < format.rate.toLong() * maxSectionSeconds &&
                        (quietOnly || quietSamples < if (samples >= format.rate * 9L) format.rate * 0.08 else format.rate * 0.4)
                    )
                }
                if (hasSignal) {
                    val startSeconds = framesRead / format.rate
                    val result = try {
                        val text = recognize(section, quietOnly)?.trim()
                        if (!quietOnly && text.isNullOrEmpty() && samples > format.rate * 4L && maxSectionSeconds > 4) {
                            // Retry only the unrecognised section in shorter requests, once.
                            transcribeSections(section, format, { gapAt(startSeconds + it) }, 4, recognize)
                        } else {
                            FileTranscript(text.orEmpty(), !text.isNullOrEmpty() || (quietOnly && text != null))
                        }
                    } catch (failure: FileRecognitionFailure) {
                        if (!hasWords) throw failure
                        // Preserve the verified prefix if the recognition service becomes unavailable.
                        texts.add(gapAt(startSeconds))
                        complete = false
                        break
                    }
                    if (result.text.isNotEmpty()) {
                        texts.add(result.text)
                        hasWords = true
                    } else if (!result.complete) {
                        texts.add(gapAt(startSeconds))
                    }
                    complete = complete && result.complete
                }
                framesRead += samples
            }
        }
        return FileTranscript(if (hasWords) texts.joinToString(" ") else "", complete)
    } finally {
        section.delete()
    }
}

private fun peakLevel(bytes: ByteArray, count: Int, encoding: Int): Double {
    val buffer = ByteBuffer.wrap(bytes, 0, count).order(ByteOrder.LITTLE_ENDIAN)
    var peak = 0.0
    while (buffer.hasRemaining()) {
        val value = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 255) - 128) / 128.0
            AudioFormat.ENCODING_PCM_16BIT -> buffer.short / 32768.0
            AudioFormat.ENCODING_PCM_FLOAT -> buffer.float.toDouble()
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val low = buffer.get().toInt() and 255
                val mid = buffer.get().toInt() and 255
                ((buffer.get().toInt() shl 16) or (mid shl 8) or low) / 8388608.0
            }
            else -> buffer.int / 2147483648.0
        }
        peak = maxOf(peak, abs(value))
    }
    return peak
}

internal class TranscriptSegments {
    private val segments = mutableListOf<String>()
    private var cachedText: String? = null

    val text: String
        get() = cachedText ?: segments.joinToString(" ").also { cachedText = it }

    fun append(text: String?) {
        if (!text.isNullOrBlank()) {
            segments.add(text)
            cachedText = null
        }
    }

    fun finish(final: String?): String {
        if (final.isNullOrBlank()) return text
        if (segments.isEmpty() || final == text || final.startsWith("$text ")) return final
        if (final == segments.last()) return text
        // Some providers revise case and punctuation only in their final callback.
        // Match whole words here, never deduplicate independently spoken segments.
        val revised = final.comparisonWords()
        val previous = text.comparisonWords()
        return when {
            previous.isNotEmpty() && (revised == previous || revised.startsWith("$previous ")) -> final
            revised.isNotEmpty() && revised == segments.last().comparisonWords() -> text.dropLast(segments.last().length) + final
            else -> "$text $final"
        }
    }

    private fun String.comparisonWords() = replace(SEPARATORS, " ").trim().lowercase()

    private companion object {
        val SEPARATORS = Regex("""[\p{P}\s]+""")
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import android.media.AudioFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Present one bounded utterance to the recognizer at a time. Some services end a file request at its first pause. */
internal suspend fun transcribeSections(
    pcm: File,
    format: PcmFormat,
    recognize: suspend (File, Boolean) -> String,
): String {
    val sampleBytes = when (format.encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
        else -> error("Unsupported PCM encoding")
    }
    val frameBytes = sampleBytes * format.channels
    require(format.rate > 0 && frameBytes > 0 && pcm.length() % frameBytes == 0L)
    val window = ByteArray(maxOf(1, format.rate / 50) * frameBytes)
    val texts = mutableListOf<String>()
    val section = File.createTempFile("utterance-", ".pcm", pcm.parentFile)
    try {
        pcm.inputStream().buffered().use { input ->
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
                            val read = input.read(window, count, window.size - count)
                            if (read < 0) { eof = true; break }
                            count += read
                        }
                        if (count == 0) break
                        val peak = peakLevel(window, count, format.encoding)
                        hasSignal = hasSignal || peak > 0.0
                        quietOnly = quietOnly && peak < 0.012
                        output.write(window, 0, count)
                        samples += count / frameBytes
                        quietSamples = if (peak < 0.012) quietSamples + count / frameBytes else 0
                        // Split at pauses or, for continuous speech, at a bounded recognizer input length.
                    } while (!eof && samples < format.rate * 12L &&
                        (quietOnly || quietSamples < if (samples >= format.rate * 9L) format.rate * 0.08 else format.rate * 0.4)
                    )
                }
                if (hasSignal) recognize(section, quietOnly).trim().takeIf(String::isNotEmpty)?.let(texts::add)
            }
        }
        return texts.joinToString(" ").also { check(it.isNotBlank()) }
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

    fun append(text: String?) {
        text?.takeIf(String::isNotBlank)?.let(segments::add)
    }

    fun finish(final: String?): String {
        val full = segments.joinToString(" ")
        return when {
            final.isNullOrBlank() -> full
            full.isEmpty() || final == full || final.startsWith("$full ") -> final
            final == segments.last() -> full
            else -> "$full $final"
        }
    }
}

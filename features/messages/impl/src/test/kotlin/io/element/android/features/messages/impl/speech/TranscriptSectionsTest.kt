// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import android.media.AudioFormat
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class TranscriptSectionsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `formatting revisions replace only the matching final or cumulative result`() {
        val parts = TranscriptSegments().apply {
            append("Guten Morgen.")
            append("kommst du mit")
        }
        assertThat(parts.finish("Kommst du mit?")).isEqualTo("Guten Morgen. Kommst du mit?")
        assertThat(parts.finish("Guten Morgen! Kommst du mit?")).isEqualTo("Guten Morgen! Kommst du mit?")
        assertThat(parts.finish("Guten Morgen! Kommst du mit? Ja.")).isEqualTo("Guten Morgen! Kommst du mit? Ja.")
        val repeated = TranscriptSegments().apply { append("Ja."); append("Ja.") }
        assertThat(repeated.finish(null)).isEqualTo("Ja. Ja.")
    }

    @Test
    fun `a recognizer's final callback cannot replace the preceding segments with its last sentence`() {
        val segments = TranscriptSegments().apply { append("Erster Satz."); append("Zweiter Satz.") }
        assertThat(segments.finish("Zweiter Satz.")).isEqualTo("Erster Satz. Zweiter Satz.")
        assertThat(segments.finish("Schluss.")).isEqualTo("Erster Satz. Zweiter Satz. Schluss.")
        assertThat(segments.finish("Erster Satz. Zweiter Satz. Schluss.")).isEqualTo("Erster Satz. Zweiter Satz. Schluss.")
        assertThat(segments.finish(null)).isEqualTo("Erster Satz. Zweiter Satz.")
    }

    @Test
    fun `decoder buffers can split frames and recognition starts before the last buffer`() = runTest {
        val bytes = ByteArray(30000) { 60 }
        var index = 0
        val received = ByteArrayOutputStream()
        val result = transcribeStream(folder.root, PcmFormat(1000, 1, AudioFormat.ENCODING_PCM_16BIT), { "gap" }, next = {
            if (index >= bytes.size) null else bytes.copyOfRange(index, minOf(bytes.size, index + 237)).also { index += it.size }
        }) { file, _ ->
            if (received.size() == 0) assertThat(index).isLessThan(bytes.size)
            received.write(file.readBytes())
            "ok"
        }
        assertThat(result.text).isEqualTo("ok ok")
        assertThat(received.toByteArray()).isEqualTo(bytes)
        assertThat(folder.root.listFiles()).isEmpty()
    }

    @Test
    fun `a long recording with pauses sends every voiced sample through recognition including the final one`() = runTest {
        val rate = 16000
        val pcm = folder.newFile()
        val samples = listOf(1 to 10000, 1 to 0, 27 to 9000, 1 to 0, 2 to 14000)
        val expectedSpeech = samples.sumOf { (seconds, level) -> if (level != 0) seconds * rate else 0 }
        pcm.outputStream().buffered().use { out ->
            samples.forEach { (seconds, level) -> repeat(seconds * rate) { out.write(level); out.write(level shr 8) } }
        }
        val delivered = ByteArrayOutputStream()
        var requests = 0
        val result = transcribeSections(pcm, PcmFormat(rate, 1, AudioFormat.ENCODING_PCM_16BIT), gapAt = { error("Unexpected gap") }) { chunk, _ ->
            val bytes = chunk.readBytes()
            assertThat(bytes.size).isAtMost(12 * rate * 2)
            delivered.write(bytes)
            "Teil ${++requests}"
        }
        val bytes = delivered.toByteArray()
        assertThat((0 until bytes.size step 2).count { bytes[it] != 0.toByte() || bytes[it + 1] != 0.toByte() }).isEqualTo(expectedSpeech)
        assertThat((bytes.last().toInt() and 255) * 256 + (bytes[bytes.size - 2].toInt() and 255)).isEqualTo(14000)
        assertThat(requests).isAtLeast(5)
        assertThat(result).isEqualTo(FileTranscript((1..requests).joinToString(" ") { "Teil $it" }, true))
    }

    @Test
    fun `a short missed passage leaves a timed gap and later speech stays visible`() = runTest {
        val pcm = folder.newFile()
        pcm.writeBytes(ByteArray(6 * 2 * 1000) { i -> if (i / 2000 % 2 == 0) 48 else 0 })
        val answers = listOf("Anfang", "", "Ende").iterator()
        val result = transcribeSections(pcm, PcmFormat(1000, 1, AudioFormat.ENCODING_PCM_16BIT), gapAt = { "gap@$it" }) { _, _ -> answers.next() }
        assertThat(result).isEqualTo(FileTranscript("Anfang gap@1 Ende", false))
    }

    @Test
    fun `a partially read long section is retried in order without dropping the ending`() = runTest {
        val pcm = folder.newFile()
        pcm.writeBytes(ByteArray(10 * 2 * 1000) { 48 })
        val seconds = mutableListOf<Int>()
        val result = transcribeSections(pcm, PcmFormat(1000, 1, AudioFormat.ENCODING_PCM_16BIT), gapAt = { "gap" }) { part, _ ->
            val duration = (part.length() / 2000).toInt()
            seconds.add(duration)
            if (duration > 4) null else "Teil ${seconds.size - 1}"
        }
        assertThat(seconds).containsExactly(10, 4, 4, 2).inOrder()
        assertThat(result).isEqualTo(FileTranscript("Teil 1 Teil 2 Teil 3", true))
    }

    @Test
    fun `silent audio gives the no speech result without starting recognition`() = runTest {
        val pcm = folder.newFile()
        pcm.writeBytes(ByteArray(2000))
        val result = transcribeSections(pcm, PcmFormat(1000, 1, AudioFormat.ENCODING_PCM_16BIT), gapAt = { error("Unexpected gap") }) { _, _ ->
            error("Unexpected recognizer call")
        }
        assertThat(result).isEqualTo(FileTranscript("", true))
    }

    @Test
    fun `short unintelligible audio gives a no speech result and can be retried`() = runTest {
        val pcm = folder.newFile()
        pcm.writeBytes(ByteArray(2000) { 48 })
        val result = transcribeSections(pcm, PcmFormat(1000, 1, AudioFormat.ENCODING_PCM_16BIT), gapAt = { "gap" }) { _, _ -> "" }
        assertThat(result).isEqualTo(FileTranscript("", false))
    }

    @Test
    fun `a recognition service failure after a successful section keeps the prefix`() = runTest {
        val pcm = folder.newFile()
        pcm.writeBytes(ByteArray(14 * 2000) { 48 })
        var first = true
        val result = transcribeSections(pcm, PcmFormat(1000, 1, AudioFormat.ENCODING_PCM_16BIT), gapAt = { "gap@$it" }) { _, _ ->
            if (!first) throw FileRecognitionFailure()
            first = false
            "Anfang"
        }
        assertThat(result).isEqualTo(FileTranscript("Anfang gap@12", false))
    }
}

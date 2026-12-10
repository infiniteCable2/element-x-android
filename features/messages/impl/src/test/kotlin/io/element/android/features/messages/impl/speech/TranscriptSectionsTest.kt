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
    fun `a recognizer's final callback cannot replace the preceding segments with its last sentence`() {
        val segments = TranscriptSegments().apply { append("Erster Satz."); append("Zweiter Satz.") }
        assertThat(segments.finish("Zweiter Satz.")).isEqualTo("Erster Satz. Zweiter Satz.")
        assertThat(segments.finish("Schluss.")).isEqualTo("Erster Satz. Zweiter Satz. Schluss.")
        assertThat(segments.finish("Erster Satz. Zweiter Satz. Schluss.")).isEqualTo("Erster Satz. Zweiter Satz. Schluss.")
        assertThat(segments.finish(null)).isEqualTo("Erster Satz. Zweiter Satz.")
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
        val result = transcribeSections(pcm, PcmFormat(rate, 1, AudioFormat.ENCODING_PCM_16BIT)) { chunk, _ ->
            val bytes = chunk.readBytes()
            assertThat(bytes.size).isAtMost(12 * rate * 2)
            delivered.write(bytes)
            "Teil ${++requests}"
        }
        val bytes = delivered.toByteArray()
        assertThat((0 until bytes.size step 2).count { bytes[it] != 0.toByte() || bytes[it + 1] != 0.toByte() }).isEqualTo(expectedSpeech)
        assertThat((bytes.last().toInt() and 255) * 256 + (bytes[bytes.size - 2].toInt() and 255)).isEqualTo(14000)
        assertThat(requests).isAtLeast(5)
        assertThat(result).isEqualTo((1..requests).joinToString(" ") { "Teil $it" })
    }
}

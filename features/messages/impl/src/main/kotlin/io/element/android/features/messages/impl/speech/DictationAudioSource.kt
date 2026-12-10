// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import android.annotation.SuppressLint
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.speech.RecognizerIntent
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.Closeable
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** EOF on this pipe is the end of a segmented recognition session, including after long pauses. */
@RequiresApi(33)
internal class DictationAudioSource : Closeable {
    private val pipe = ParcelFileDescriptor.createPipe()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var recording = false
    private var started = false

    fun configure(intent: Intent) {
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
    }

    @SuppressLint("MissingPermission") // The composer's recording control owns the runtime permission.
    fun start(onLevel: (Float) -> Unit, onFailure: () -> Unit) {
        check(!started)
        started = true
        recording = true
        thread(name = "ElementDictation") {
            var recorder: AudioRecord? = null
            try {
                val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                require(minimum > 0)
                val source = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, 4096))
                recorder = source
                val fd = pipe[1].fileDescriptor
                Os.fcntlInt(fd, OsConstants.F_SETFL, Os.fcntlInt(fd, OsConstants.F_GETFL, 0) or OsConstants.O_NONBLOCK)
                if (recording) source.startRecording()
                val buffer = ByteArray(SAMPLE_RATE / 25 * 2)
                var frames = 0
                while (recording) {
                    val count = source.read(buffer, 0, buffer.size)
                    check(count > 0)
                    if (frames++ % 2 == 0) {
                        var sum = 0.0
                        for (i in 0 until count - 1 step 2) {
                            val sample = ((buffer[i].toInt() and 255) or (buffer[i + 1].toInt() shl 8)) / 32768.0
                            sum += sample * sample
                        }
                        val rms = (4 * sqrt(sum / maxOf(1, count / 2))).toFloat().coerceIn(0f, 1f)
                        main.post { if (recording) onLevel(rms) }
                    }
                    var offset = 0
                    var lastWrite = SystemClock.elapsedRealtime()
                    while (recording && offset < count) {
                        try {
                            offset += Os.write(fd, buffer, offset, count - offset)
                            lastWrite = SystemClock.elapsedRealtime()
                        } catch (e: ErrnoException) {
                            if (e.errno != OsConstants.EAGAIN) throw e
                            check(SystemClock.elapsedRealtime() - lastWrite < 4000) { "Recognizer stopped reading its audio source" }
                            Thread.sleep(10)
                        }
                    }
                }
            } catch (_: Exception) {
                if (recording) main.post(onFailure)
            } finally {
                recorder?.release()
                pipe[1].close()
            }
        }
    }

    fun finish() {
        recording = false
        if (!started) pipe[1].close()
    }

    override fun close() {
        finish()
        pipe[0].close()
    }

    private companion object {
        const val SAMPLE_RATE = 16000
    }
}

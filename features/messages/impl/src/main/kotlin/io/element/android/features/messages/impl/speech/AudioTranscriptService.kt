/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.messages.impl.speech

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.system.Os
import android.system.OsConstants
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.compose.runtime.staticCompositionLocalOf
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.messages.impl.R
import io.element.android.features.messages.impl.timeline.model.event.TranscriptMedia
import io.element.android.libraries.di.RoomScope
import io.element.android.libraries.matrix.api.media.MatrixMediaLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

internal val LocalAudioTranscriptService = staticCompositionLocalOf<AudioTranscriptService?> { null }

internal class TranscriptMediaFailure(val messageRes: Int) : Exception()

@SingleIn(RoomScope::class)
@Inject
class AudioTranscriptService(private val loader: MatrixMediaLoader) {
    private val cache = LruCache<Pair<io.element.android.libraries.matrix.api.media.MediaSource, String>, FileTranscript>(64)

    @RequiresApi(33)
    internal suspend fun transcribe(context: Context, content: TranscriptMedia): FileTranscript {
        val locale = Locale.getDefault().toLanguageTag()
        val key = content.mediaSource to locale
        cache.get(key)?.let { return it }
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) throw TranscriptMediaFailure(R.string.error_local_transcript)
        val pcm = File.createTempFile("transcript-", ".pcm", context.cacheDir)
        try {
            val format = withContext(Dispatchers.IO) {
                loader.downloadMediaFile(content.mediaSource, content.mimeType, content.filename).getOrElse { failure ->
                    if (failure is CancellationException) throw failure
                    throw TranscriptMediaFailure(R.string.screen_room_transcript_download)
                }.use { file ->
                    try {
                        decodeAudio(file.path(), pcm)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        throw TranscriptMediaFailure(R.string.screen_room_transcript_audio_track)
                    }
                }
            }
            val text = withContext(Dispatchers.IO) {
                transcribeSections(pcm, format, gapAt = { seconds ->
                    context.getString(R.string.screen_room_transcript_gap, seconds / 60, seconds % 60)
                }) { section, _ ->
                    ParcelFileDescriptor.open(section, ParcelFileDescriptor.MODE_READ_ONLY).use { audio ->
                        val length = section.length()
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
                            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audio)
                            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, format.channels)
                            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, format.rate)
                            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, format.encoding)
                            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                        }
                        val result = recognizeFile(context, intent)
                        // A recognizer can ignore EXTRA_AUDIO_SOURCE. Never display microphone results for a file.
                        val consumed = Os.lseek(audio.fileDescriptor, 0, OsConstants.SEEK_CUR)
                        when {
                            consumed == length && length > 0 -> result
                            consumed == 0L -> throw FileRecognitionFailure()
                            else -> null // A partially read utterance cannot be reported as complete.
                        }
                    }
                }
            }
            if (text.complete && text.text.isNotEmpty()) cache.put(key, text)
            return text
        } finally {
            pcm.delete()
        }
    }

    @RequiresApi(33)
    private suspend fun recognizeFile(context: Context, intent: Intent): String = withContext(Dispatchers.Main.immediate) {
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        try {
            val answer = CompletableDeferred<String>()
            val segments = TranscriptSegments()
            recognizer.setRecognitionListener(object : SpeechListener() {
                override fun onSegmentResults(segmentResults: Bundle) {
                    segments.append(segmentResults.recognizedText())
                }

                override fun onEndOfSegmentedSession() {
                    answer.complete(segments.finish(null))
                }

                override fun onResults(results: Bundle?) {
                    answer.complete(segments.finish(results?.recognizedText()))
                }

                override fun onError(error: Int) {
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        answer.complete(segments.finish(null))
                    } else {
                        answer.completeExceptionally(FileRecognitionFailure(error))
                    }
                }
            })
            recognizer.startListening(intent)
            withTimeoutOrNull(10 * 60_000L) { answer.await() } ?: throw FileRecognitionFailure()
        } finally {
            recognizer.destroy()
        }
    }
}

internal fun Bundle.recognizedText(): String? =
    getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf(String::isNotEmpty)

internal abstract class SpeechListener : RecognitionListener {
    override fun onReadyForSpeech(params: Bundle?) = Unit
    override fun onBeginningOfSpeech() = Unit
    override fun onRmsChanged(rmsdB: Float) = Unit
    override fun onBufferReceived(buffer: ByteArray?) = Unit
    override fun onEndOfSpeech() = Unit
    override fun onPartialResults(partialResults: Bundle?) = Unit
    override fun onEvent(eventType: Int, params: Bundle?) = Unit
}

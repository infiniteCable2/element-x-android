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
import io.element.android.libraries.di.annotations.RoomCoroutineScope
import kotlinx.coroutines.CoroutineScope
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

internal val LocalAudioTranscriptService = staticCompositionLocalOf<AudioTranscriptService?> { null }

internal class TranscriptMediaFailure(val messageRes: Int) : Exception()

@SingleIn(RoomScope::class)
@Inject
class AudioTranscriptService(
    private val loader: MatrixMediaLoader,
    @RoomCoroutineScope roomScope: CoroutineScope,
) {
    internal val transcripts = ChatTranscripts(roomScope)

    @RequiresApi(33)
    internal suspend fun transcribe(context: Context, content: TranscriptMedia, locale: String): FileTranscript {
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) throw TranscriptMediaFailure(R.string.error_local_transcript)
        return withContext(Dispatchers.IO) {
            loader.downloadMediaFile(content.mediaSource, content.mimeType, content.filename).getOrElse { failure ->
                if (failure is CancellationException) throw failure
                throw TranscriptMediaFailure(R.string.screen_room_transcript_download)
            }.use { file ->
                withDecodedAudio(file.path()) { format, next ->
                    transcribeStream(context.cacheDir, format, next = next, gapAt = { seconds ->
                        context.getString(R.string.screen_room_transcript_gap, seconds / 60, seconds % 60)
                    }) { section, _ ->
                        ParcelFileDescriptor.open(section, ParcelFileDescriptor.MODE_READ_ONLY).use { audio ->
                            val length = section.length()
                            val intent = localSpeechIntent(locale).apply {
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
            }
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

/** Same quality profile for live dictation and decoded voice/video notes. */
internal fun localSpeechIntent(locale: String): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
    if (Build.VERSION.SDK_INT >= 33) {
        putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
        // Leave trailing punctuation visible in partial results (Android default).
    }
}

// With formatting enabled Android returns the formatted hypothesis first and the raw one second.
internal fun Bundle.recognizedText(): String? =
    getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull { it.isNotBlank() }?.trim()

internal abstract class SpeechListener : RecognitionListener {
    override fun onReadyForSpeech(params: Bundle?) = Unit
    override fun onBeginningOfSpeech() = Unit
    override fun onRmsChanged(rmsdB: Float) = Unit
    override fun onBufferReceived(buffer: ByteArray?) = Unit
    override fun onEndOfSpeech() = Unit
    override fun onPartialResults(partialResults: Bundle?) = Unit
    override fun onEvent(eventType: Int, params: Bundle?) = Unit
}

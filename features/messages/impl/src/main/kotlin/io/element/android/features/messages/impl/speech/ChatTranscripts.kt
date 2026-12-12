// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import android.speech.SpeechRecognizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.element.android.features.messages.impl.R
import io.element.android.libraries.matrix.api.media.MediaSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class TranscriptKey(val source: MediaSource, val locale: String)

internal class TranscriptResult {
    var running by mutableStateOf(false)
    var transcript by mutableStateOf<FileTranscript?>(null)
    var failure by mutableStateOf<Int?>(null)
}

/** The room owns the work. Different occurrences share recognition, never expansion. */
internal class ChatTranscripts(private val scope: CoroutineScope) {
    private val recognition = Mutex()
    private val entries = LinkedHashMap<TranscriptKey, TranscriptResult>(64, 0.75f, true)
    private val open = androidx.compose.runtime.mutableStateMapOf<Pair<Any, TranscriptKey>, Boolean>()

    fun expanded(id: Any, key: TranscriptKey) = open[id to key] == true

    fun setExpanded(id: Any, key: TranscriptKey, value: Boolean) {
        if (value) open[id to key] = true else open.remove(id to key)
    }

    fun result(key: TranscriptKey) = entries.getOrPut(key) { TranscriptResult() }

    fun request(key: TranscriptKey, work: suspend () -> FileTranscript) {
        val entry = result(key)
        if (entry.running || entry.transcript?.complete == true) return
        entry.running = true
        entry.failure = null
        scope.launch(Dispatchers.Main.immediate) {
            try {
                entry.transcript = recognition.withLock { work() }
            } catch (_: TimeoutCancellationException) {
                entry.failure = R.string.screen_room_transcript_retry
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: TranscriptMediaFailure) {
                entry.failure = failure.messageRes
            } catch (failure: FileRecognitionFailure) {
                entry.failure = when (failure.code) {
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> R.string.screen_room_transcript_language
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> R.string.screen_room_transcript_busy
                    else -> R.string.screen_room_transcript_retry
                }
            } catch (_: Exception) {
                entry.failure = R.string.error_local_transcript
            } finally {
                entry.running = false
                while (entries.size > 64) {
                    val victim = entries.entries.firstOrNull { !it.value.running } ?: break
                    entries.remove(victim.key)
                    open.keys.filter { it.second == victim.key }.forEach { open.remove(it) }
                }
            }
        }
    }
}

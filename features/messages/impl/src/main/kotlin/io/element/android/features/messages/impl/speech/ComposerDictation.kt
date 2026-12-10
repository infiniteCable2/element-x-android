/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.messages.impl.speech

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/** Uses the editor's IME connection so mentions, formatting and text outside this utterance survive. */
internal class ComposerDictation {
    var active by mutableStateOf(false)
        private set
    var finishing by mutableStateOf(false)
        private set
    var levels by mutableStateOf(List(18) { 0f })
        private set
    private fun addLevel(level: Float) {
        levels = levels.drop(1) + level.coerceIn(0f, 1f)
    }

    private var recognizer: SpeechRecognizer? = null
    private var finishEdit: ((Boolean) -> Unit)? = null
    private val callbacks = Handler(Looper.getMainLooper())
    private var finishListening: (() -> Unit)? = null
    private var afterFinal: (() -> Unit)? = null

    @RequiresApi(31)
    fun start(context: Context, editor: EditText, onError: () -> Unit) {
        if (active) return
        val input = editor.onCreateInputConnection(EditorInfo()) ?: return onError()
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return onError()
        val left = editor.selectionStart.coerceAtLeast(0)
        val right = editor.selectionEnd.coerceAtLeast(0)
        val start = minOf(left, right)
        val selected = editor.text.subSequence(start, maxOf(left, right))
        val prefix = if (start > 0 && !editor.text[start - 1].isWhitespace()) " " else ""
        var rendered: String? = null
        fun prepareEdit(): Boolean {
            if (!editor.hasFocus()) return false
            val expected = rendered ?: selected.toString()
            val end = start + expected.length
            val editable = editor.text
            if (end > editable.length || !editable.regionMatches(start, expected, 0, expected.length)) return false
            if (rendered == null) {
                if (editor.selectionStart != left || editor.selectionEnd != right) return false
            } else if (editor.selectionStart != end || editor.selectionEnd != end) return false
            if (BaseInputConnection.getComposingSpanStart(editable) == start && BaseInputConnection.getComposingSpanEnd(editable) == end) return true
            // Samsung Keyboard and other IMEs can finish or move their composing span between partial results.
            // Restore only the unchanged range this dictation owns, preserving the rest of the draft.
            input.finishComposingText()
            return input.setSelection(start, end)
        }
        active = true
        reportTimeout = onError
        var accumulated = ""
        var partial = ""
        var sessionSegments = ""
        fun words(vararg words: String) = words.filter(String::isNotBlank).joinToString(" ")
        fun visibleText() = words(accumulated, sessionSegments, partial)
        fun render() {
            val text = visibleText()
            if (text.isNotBlank() && prepareEdit()) {
                val next = prefix + text
                if (input.setComposingText(next, 1)) rendered = next
            }
        }
        finishEdit = { discard ->
            rendered?.let { previous ->
                if (discard && prepareEdit()) {
                    input.commitText(selected, 1)
                } else if (BaseInputConnection.getComposingSpanStart(editor.text) == start &&
                    BaseInputConnection.getComposingSpanEnd(editor.text) == start + previous.length
                ) {
                    input.finishComposingText()
                }
            }
        }
        fun complete() {
            val accepted = visibleText().isNotBlank() && prepareEdit() && input.commitText(prefix + visibleText(), 1)
            if (accepted) rendered = null
            val send = afterFinal
            close(discard = !accepted)
            if (accepted) send?.invoke()
        }

        fun listen(withAudioSource: Boolean) {
            if (!active || finishing) return
            val service = try {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } catch (_: RuntimeException) {
                close(discard = false)
                onError()
                return
            }
            recognizer = service
            var source: DictationAudioSource? = null
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            fun endSession(finalText: String?) {
                if (recognizer !== service) return
                if (finalText != null) {
                    if (sessionSegments.isBlank() || finalText == sessionSegments || finalText.startsWith(sessionSegments + " ")) {
                        sessionSegments = finalText
                    } else if (!sessionSegments.endsWith(finalText)) {
                        sessionSegments = words(sessionSegments, finalText)
                    }
                    partial = ""
                }
                accumulated = visibleText()
                sessionSegments = ""
                partial = ""
                render()
                if (finishing) {
                    complete()
                } else {
                    // Older recognizers may finish an utterance, even with a segmented request.
                    recognizer = null
                    releaseSource?.invoke()
                    releaseSource = null
                    service.destroy()
                    finishListening = ::complete
                    callbacks.postDelayed({ listen(false) }, 200)
                }
            }
            fun fail() {
                if (recognizer !== service) return
                close(discard = false)
                onError()
            }

            try {
                if (Build.VERSION.SDK_INT >= 33 && withAudioSource) {
                    val microphone = DictationAudioSource()
                    source = microphone
                    releaseSource = microphone::close
                    microphone.configure(intent)
                    finishListening = microphone::finish
                } else {
                    releaseSource = null
                    finishListening = service::stopListening
                }
                service.setRecognitionListener(object : SpeechListener() {
                    override fun onRmsChanged(rmsdB: Float) {
                        if (recognizer === service && source == null) addLevel(rmsdB / 12f)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        if (recognizer !== service) return
                        partial = partialResults?.recognizedText() ?: return
                        render()
                    }
                    override fun onSegmentResults(segmentResults: Bundle) {
                        if (recognizer !== service) return
                        sessionSegments = words(sessionSegments, segmentResults.recognizedText() ?: return)
                        partial = ""
                        render()
                    }
                    override fun onEndOfSegmentedSession() = endSession(null)
                    override fun onResults(results: Bundle?) = endSession(results?.recognizedText())
                    override fun onError(error: Int) {
                        if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH) endSession(null)
                        else fail()
                    }
                })
                service.startListening(intent)
                if (Build.VERSION.SDK_INT >= 33) source?.start(
                    onLevel = { if (recognizer === service) addLevel(it) },
                    onFailure = { if (recognizer === service) endSession(null) },
                )
            } catch (_: RuntimeException) {
                fail()
            }
        }
        listen(withAudioSource = true)
    }

    private var reportTimeout: (() -> Unit)? = null
    private var releaseSource: (() -> Unit)? = null

    fun pause(then: (() -> Unit)? = null) {
        if (!active) return
        if (then != null) afterFinal = then
        if (!finishing) {
            finishing = true
            finishListening?.invoke()
            if (finishing) callbacks.postDelayed({
                if (finishing) {
                    val notify = reportTimeout
                    close(discard = false)
                    notify?.invoke()
                }
            }, 5000)
        }
    }

    fun close(discard: Boolean) {
        val service = recognizer
        recognizer = null
        callbacks.removeCallbacksAndMessages(null)
        releaseSource?.invoke()
        releaseSource = null
        finishListening = null
        reportTimeout = null
        finishEdit?.invoke(discard)
        finishEdit = null
        afterFinal = null
        active = false
        finishing = false
        levels = List(18) { 0f }
        service?.destroy()
    }
}

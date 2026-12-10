/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.messages.impl.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/** Uses the editor's IME connection so mentions, formatting and text outside this utterance survive. */
internal class ComposerDictation {
    var active by mutableStateOf(false)
        private set
    var finishing by mutableStateOf(false)
        private set
    var level by mutableFloatStateOf(0f)
        private set
    private var recognizer: SpeechRecognizer? = null
    private var finishEdit: ((Boolean) -> Unit)? = null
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
        var provisional = false
        fun stillComposing() = !provisional || BaseInputConnection.getComposingSpanStart(editor.text) >= 0
        val service = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer = service
        active = true
        finishEdit = { discard ->
            if (discard && provisional && stillComposing()) input.commitText(selected, 1)
            input.finishComposingText()
        }
        service.setRecognitionListener(object : SpeechListener() {
            override fun onRmsChanged(rmsdB: Float) {
                if (recognizer === service) level = (rmsdB / 12f).coerceIn(0f, 1f)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (recognizer !== service || !editor.hasFocus() || !stillComposing()) return
                partialResults?.recognizedText()?.let { provisional = input.setComposingText(prefix + it, 1) }
            }
            override fun onResults(results: Bundle?) {
                if (recognizer !== service) return
                val result = results?.recognizedText()
                val accepted = result != null && editor.hasFocus() && stillComposing() && input.commitText(prefix + result, 1)
                val completed = afterFinal
                close(discard = !accepted)
                if (accepted) completed?.invoke() else onError()
            }
            override fun onError(error: Int) {
                if (recognizer !== service) return
                close(discard = true)
                onError()
            }
        })
        try {
            service.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            })
        } catch (_: RuntimeException) {
            close(discard = true)
            onError()
        }
    }

    fun pause(then: (() -> Unit)? = null) {
        if (!active) return
        if (then != null) afterFinal = then
        if (!finishing) {
            finishing = true
            recognizer?.stopListening()
        }
    }

    fun close(discard: Boolean) {
        val service = recognizer
        recognizer = null
        finishEdit?.invoke(discard)
        finishEdit = null
        afterFinal = null
        active = false
        finishing = false
        level = 0f
        service?.destroy()
    }
}

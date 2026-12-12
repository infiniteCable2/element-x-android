// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import com.google.common.truth.Truth.assertThat
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.Runs
import io.mockk.slot
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import org.junit.Test
import org.robolectric.Robolectric

class ComposerDictationTest : RobolectricTest() {
    @Test
    fun `file recognition requests quality formatting and preserves the selected language`() {
        val request = localSpeechIntent("de-DE")
        assertThat(request.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE)).isEqualTo("de-DE")
        assertThat(request.getStringExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING)).isEqualTo(RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
        assertThat(request.hasExtra(RecognizerIntent.EXTRA_HIDE_PARTIAL_TRAILING_PUNCTUATION)).isFalse()
        assertThat(request.hasExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS)).isFalse()
    }

    @Test
    fun `select the formatted hypothesis without appending the raw one`() {
        fun words(vararg alternatives: String) = Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(*alternatives))
        }.recognizedText()
        assertThat(words("Hallo, wie geht es dir?", "hallo wie geht es dir")).isEqualTo("Hallo, wie geht es dir?")
        assertThat(words("hallo")).isEqualTo("hallo")
        assertThat(words(" ", "hallo")).isEqualTo("hallo")
        assertThat(words()).isNull()
    }

    @Test
    fun `speech pauses retain editable text and only an explicit finish may send`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val editor = EditText(activity)
        activity.setContentView(editor)
        editor.setText("Route")
        editor.setSelection(editor.length())
        editor.requestFocus()
        val service = mockk<SpeechRecognizer>(relaxed = true)
        val listener = slot<RecognitionListener>()
        val dictation = ComposerDictation()
        mockkStatic(SpeechRecognizer::class)
        mockkConstructor(DictationAudioSource::class)
        try {
            every { SpeechRecognizer.isOnDeviceRecognitionAvailable(any()) } returns true
            every { SpeechRecognizer.createOnDeviceSpeechRecognizer(any()) } returns service
            every { service.setRecognitionListener(capture(listener)) } just Runs
            every { anyConstructed<DictationAudioSource>().start(any(), any()) } just Runs
            val request = slot<Intent>()
            every { service.startListening(capture(request)) } just Runs
            var sends = 0
            dictation.start(activity, editor) { error("Recognition failed") }
            assertThat(request.captured.getStringExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING)).isEqualTo(RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
            assertThat(request.captured.hasExtra(RecognizerIntent.EXTRA_HIDE_PARTIAL_TRAILING_PUNCTUATION)).isFalse()
            assertThat(request.captured.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)).isTrue()
            fun result(text: String) = Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
            }
            listener.captured.onPartialResults(result("zum?"))
            assertThat(editor.text.toString()).isEqualTo("Route zum?")
            // An open keyboard can finish the shared composing span between recognizer callbacks.
            editor.onCreateInputConnection(EditorInfo())!!.finishComposingText()
            listener.captured.onSegmentResults(result("zum See"))
            assertThat(dictation.active).isTrue()
            listener.captured.onPartialResults(result("bitte"))
            editor.onCreateInputConnection(EditorInfo())!!.finishComposingText()
            assertThat(editor.text.toString()).isEqualTo("Route zum See bitte")
            listener.captured.onSegmentResults(result("bitte"))
            assertThat(sends).isEqualTo(0)
            dictation.pause { sends++ }
            listener.captured.onEndOfSegmentedSession()
            assertThat(sends).isEqualTo(1)
            assertThat(dictation.active).isFalse()
            assertThat(editor.text.toString()).isEqualTo("Route zum See bitte")
            listener.captured.onEndOfSegmentedSession()
            assertThat(sends).isEqualTo(1)
            dictation.start(activity, editor) { error("Recognition failed") }
            listener.captured.onResults(result("noch ein Abschnitt"))
            editor.onCreateInputConnection(EditorInfo())!!.finishComposingText()
            assertThat(dictation.active).isTrue()
            dictation.close(discard = true)
            assertThat(editor.text.toString()).isEqualTo("Route zum See bitte")
            dictation.start(activity, editor) { error("Recognition failed") }
            listener.captured.onPartialResults(result("morgen"))
            editor.onCreateInputConnection(EditorInfo())!!.finishComposingText()
            editor.text.replace(editor.length() - 6, editor.length(), "heute")
            listener.captured.onPartialResults(result("morgen früh"))
            dictation.close(discard = true)
            assertThat(editor.text.toString()).isEqualTo("Route zum See bitte heute")
        } finally {
            dictation.close(discard = false)
            unmockkConstructor(DictationAudioSource::class)
            unmockkStatic(SpeechRecognizer::class)
        }
    }
}

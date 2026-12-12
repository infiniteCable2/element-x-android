// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import com.google.common.truth.Truth.assertThat
import io.element.android.features.messages.impl.timeline.components.event.PreviewPolicy
import io.element.android.libraries.matrix.api.media.MediaSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test

class MediaReviewTest {
    @Test
    fun `levels retain a bounded rolling history`() {
        val levels = CaptureLevels()
        repeat(400) { levels.add(it / 400f) }
        levels.add(Float.NaN)
        assertThat(levels.size).isEqualTo(128)
        assertThat(levels.first()).isEqualTo(272 / 400f)
        assertThat(levels.last()).isEqualTo(399 / 400f)
        levels.reset()
        assertThat(levels).isEmpty()
    }

    @Test
    fun `silent preview respects size network motion visibility and duration`() {
        assertThat(PreviewPolicy.allowed(null, true, true, true)).isFalse()
        assertThat(PreviewPolicy.allowed(8_388_609, true, true, true)).isFalse()
        assertThat(PreviewPolicy.allowed(100, false, true, true)).isFalse()
        assertThat(PreviewPolicy.allowed(100, true, false, true)).isFalse()
        assertThat(PreviewPolicy.allowed(100, true, true, false)).isFalse()
        assertThat(PreviewPolicy.allowed(100, true, true, true)).isTrue()
        assertThat(PreviewPolicy.limit(9_000)).isEqualTo(9_000L)
        assertThat(PreviewPolicy.limit(186_000)).isEqualTo(6_000L)
        assertThat(PreviewPolicy.limit(0)).isEqualTo(6_000L)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `one recognizer per room sharing work but not expansion across messages`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = ChatTranscripts(this)
            val a = TranscriptKey(MediaSource("mxc://example.com/a"), "de")
            val b = a.copy(locale = "en")
            store.setExpanded("first", a, true)
            assertThat(store.expanded("second", a)).isFalse()
            assertThat(store.expanded("first", a)).isTrue()
            val gate = CompletableDeferred<Unit>()
            val calls = mutableListOf<String>()
            store.request(a) {
                calls += "first"
                gate.await()
                FileTranscript("ok", true)
            }
            store.request(a) { error("duplicate") }
            store.request(b) {
                calls += "other"
                FileTranscript("other", false)
            }
            runCurrent()
            assertThat(calls).containsExactly("first")
            store.setExpanded("first", a, false)
            gate.complete(Unit)
            runCurrent()
            assertThat(store.result(a).transcript?.text).isEqualTo("ok")
            store.request(a) { error("repeat") }
            store.request(b) { calls += "retry"; FileTranscript("retry", true) }
            runCurrent()
            assertThat(calls).containsExactly("first", "other", "retry").inOrder()
        } finally {
            Dispatchers.resetMain()
        }
    }
}

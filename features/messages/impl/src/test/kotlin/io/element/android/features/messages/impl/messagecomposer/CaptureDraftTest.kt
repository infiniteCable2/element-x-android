// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import com.google.common.truth.Truth.assertThat
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.robolectric.RuntimeEnvironment

class CaptureDraftTest : RobolectricTest() {
    @get:Rule val folder = TemporaryFolder()

    private fun open() = CaptureDraft(folder.root, RuntimeEnvironment.getApplication().contentResolver)

    @Test
    fun `copy failure preserves the preceding draft and a restart restores its media`() = runTest {
        val draft = open()
        draft.append("First", "audio/mp4", 800, listOf(0.5f)) { it.writeText("audio") }
        val failed = runCatching { draft.append("Next", "video/mp4", 100, null) { error("copy interrupted") } }
        assertThat(failed.isFailure).isTrue()
        val restored = open().apply { load() }
        assertThat(restored.parts.value).isEqualTo(draft.parts.value)
        assertThat(restored.parts.value.map { it.text }).containsExactly("First", null).inOrder()
        assertThat(restored.file(restored.parts.value.last()).readText()).isEqualTo("audio")
    }

    @Test
    fun `interrupted sends require reconciliation across process restarts`() = runTest {
        val draft = open()
        draft.append("Question", "video/mp4", 800, null) { it.writeText("clip") }
        val ids = draft.parts.value.mapTo(mutableSetOf()) { it.id }
        runCatching { draft.sendOnce(ids) { error("no acknowledgement") } }
        val restored = open().apply { load() }
        assertThat(restored.uncertainParts.value).isEqualTo(ids)
        var sends = 0
        assertThat(runCatching { restored.sendOnce(ids) { sends++ } }.isFailure).isTrue()
        assertThat(sends).isEqualTo(0)
        restored.resolveInterrupted(alreadySent = true)
        val checked = open().apply { load() }
        assertThat(checked.parts.value).isEmpty()
        assertThat(checked.uncertainParts.value).isEmpty()
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import android.net.Uri
import com.google.common.truth.Truth.assertThat
import io.element.android.features.messages.impl.attachments.Attachment
import io.element.android.libraries.mediaviewer.test.viewer.aLocalMedia
import io.element.android.libraries.mediaupload.api.MediaOptimizationConfig
import io.element.android.libraries.preferences.api.store.VideoCompressionPreset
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
    fun `editing one picked item persists its caption and replaces just its content in order`() = runTest {
        val draft = open()
        val picked = aLocalMedia(Uri.fromFile(folder.newFile("photo.jpg").apply { writeText("original") }))
        draft.appendFiles("Before", listOf(Attachment.Media(picked, sendAsFile = true)))
        draft.appendText("After")
        val original = draft.parts.value[1]
        val edited = picked.copy(uri = Uri.fromFile(folder.newFile("edited.jpg").apply { writeText("edited") }))
        draft.updateMedia(listOf(DraftMediaEdit(original.id, edited, "A caption", MediaOptimizationConfig(false, VideoCompressionPreset.HIGH))))
        val restored = open().apply { load() }
        val result = restored.parts.value
        assertThat(result.map { it.text }).containsExactly("Before", null, "After").inOrder()
        assertThat(result[1].caption).isEqualTo("A caption")
        assertThat(result[1].sendAsFile).isTrue()
        assertThat(result[1].videoPreset).isEqualTo("HIGH")
        assertThat(restored.file(result[1]).readText()).isEqualTo("edited")
        assertThat(restored.file(original).exists()).isFalse()
    }

    @Test
    fun `removing one gallery item preserves the other caption and surrounding text after reopening`() = runTest {
        val draft = open()
        val first = aLocalMedia(Uri.fromFile(folder.newFile("first.jpg").apply { writeText("one") }))
        val second = aLocalMedia(Uri.fromFile(folder.newFile("second.jpg").apply { writeText("two") }))
        draft.appendFiles("Before", listOf(Attachment.Media(first), Attachment.Media(second)))
        draft.appendText("After")
        val media = draft.parts.value.filter { it.mime != null }
        val config = MediaOptimizationConfig(false, VideoCompressionPreset.HIGH)
        draft.updateMedia(listOf(
            DraftMediaEdit(media[0].id, first.copy(uri = draft.uri(media[0])), "Lake", config),
            DraftMediaEdit(media[1].id, second.copy(uri = draft.uri(media[1])), "Summit", config),
        ))
        val restored = open().apply { load() }
        assertThat(restored.parts.value.mapNotNull { it.caption }).containsExactly("Lake", "Summit").inOrder()
        restored.remove(media[0].id)
        val remaining = open().apply { load() }.parts.value
        assertThat(remaining.map { it.text ?: it.caption }).containsExactly("Before", "Summit", "After").inOrder()
        assertThat(draft.file(remaining[1]).readText()).isEqualTo("two")
        assertThat(draft.file(media[0]).exists()).isFalse()
    }

    @Test
    fun `pause then send during finalize stops once and keeps the finished clip`() = runTest {
        val completion = VideoCaptureCompletion()
        assertThat(completion.request(false)).isTrue()
        assertThat(completion.send).isFalse()
        assertThat(completion.request(true)).isFalse()
        assertThat(completion.send).isTrue()
        val draft = open()
        val finalized = folder.newFile("short-video.mp4").apply { writeText("finalized clip fixture") }
        draft.append("", "video/mp4", 8_000, null, isVideoNote = true) { finalized.copyTo(it) }
        finalized.delete()
        val restored = open().apply { load() }
        val clip = restored.parts.value.single()
        assertThat(clip.isVideoNote).isTrue()
        assertThat(clip.durationMs).isEqualTo(8_000)
        assertThat(restored.file(clip).readText()).isEqualTo("finalized clip fixture")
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

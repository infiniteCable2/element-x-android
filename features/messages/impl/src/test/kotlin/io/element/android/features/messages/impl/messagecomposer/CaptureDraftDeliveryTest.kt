// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.androidutils.file.OutgoingFiles
import io.element.android.libraries.matrix.api.core.EventId
import io.element.android.libraries.matrix.api.media.AudioInfo
import io.element.android.libraries.matrix.api.media.OrderedMessagePart
import io.element.android.libraries.mediaupload.api.MediaOptimizationConfig
import io.element.android.libraries.mediaupload.api.MediaOptimizationConfigProvider
import io.element.android.libraries.mediaupload.api.MediaSender
import io.element.android.libraries.mediaupload.api.MediaUploadInfo
import io.element.android.libraries.mediaupload.test.FakeMediaSender
import io.element.android.libraries.preferences.api.store.OrderedInputSupport
import io.element.android.libraries.preferences.api.store.VideoCompressionPreset
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.robolectric.RuntimeEnvironment

class CaptureDraftDeliveryTest : RobolectricTest() {
    @get:Rule val folder = TemporaryFolder()
    private val optimization = MediaOptimizationConfigProvider { MediaOptimizationConfig(false, VideoCompressionPreset.STANDARD) }

    private suspend fun draft() = CaptureDraft(folder.root, RuntimeEnvironment.getApplication().contentResolver).apply {
        append("Before", "audio/mp4", 800, listOf(0.5f)) { it.writeText("audio fixture") }
        append("Between", "audio/mp4", 800, null) { it.writeText("audio attachment") }
        appendText("After")
    }

    @Test
    fun `verified route gets exactly one gallery with ordered text and distinct audio roles`() = runTest {
        val draft = draft()
        val media = MediaUploadInfo.Audio(folder.newFile(), AudioInfo(null, null, "audio/mp4"))
        var galleries = 0
        val sender = object : MediaSender by FakeMediaSender(preProcessMediaResult = { Result.success(media) }) {
            override suspend fun sendGallery(
                mediaUploadInfos: List<MediaUploadInfo>,
                caption: String?,
                formattedCaption: String?,
                inReplyToEventId: EventId?,
                orderedParts: List<OrderedMessagePart>?,
            ): Result<Unit> {
                galleries++
                assertThat(orderedParts).containsExactly(
                    OrderedMessagePart.Text("Before"), OrderedMessagePart.Media(0),
                    OrderedMessagePart.Text("Between"), OrderedMessagePart.Media(1), OrderedMessagePart.Text("After"),
                ).inOrder()
                assertThat(mediaUploadInfos).containsExactly(MediaUploadInfo.VoiceMessage(media.file, media.audioInfo, listOf(0.5f)), media).inOrder()
                assertThat(caption).isNotEmpty()
                return Result.success(Unit)
            }
        }
        draft.deliver(OrderedInputSupport.Route.VerifiedAssistant, sender, optimization, OutgoingFiles(folder.root)) { error("Separate text event") }
        assertThat(galleries).isEqualTo(1)
        assertThat(draft.parts.value).isEmpty()
    }

    @Test
    fun `ordinary recipients receive standard text voice and audio messages in order with the original reply target`() = runTest {
        val draft = draft()
        val media = MediaUploadInfo.Audio(folder.newFile(), AudioInfo(null, null, "audio/mp4"))
        val delivered = mutableListOf<String>()
        val reply = EventId("\$parent")
        val sender = object : MediaSender by FakeMediaSender(preProcessMediaResult = { Result.success(media) }) {
            override suspend fun sendPreProcessedMedia(
                mediaUploadInfo: MediaUploadInfo,
                caption: String?,
                formattedCaption: String?,
                inReplyToEventId: EventId?,
            ): Result<Unit> {
                assertThat(inReplyToEventId).isEqualTo(reply)
                delivered += when (mediaUploadInfo) {
                    is MediaUploadInfo.VoiceMessage -> "voice"
                    is MediaUploadInfo.Audio -> "audio"
                    else -> error("Unexpected attachment")
                }
                return Result.success(Unit)
            }
        }
        draft.deliver(OrderedInputSupport.Route.OrdinaryChat, sender, optimization, OutgoingFiles(folder.root), reply) { delivered += it }
        assertThat(delivered).containsExactly("Before", "voice", "Between", "audio", "After").inOrder()
        assertThat(draft.parts.value).isEmpty()
    }

    @Test
    fun `a missing capability preserves the complete draft before uploading anything`() = runTest {
        val draft = draft()
        val before = draft.parts.value
        var uploads = 0
        val sender = FakeMediaSender(preProcessMediaResult = { uploads++; error("Unexpected upload") })
        val result = runCatching { draft.deliver(OrderedInputSupport.Route.Unavailable, sender, optimization, OutgoingFiles(folder.root)) { error("Separate text event") } }
        assertThat(result.isFailure).isTrue()
        assertThat(uploads).isEqualTo(0)
        assertThat(draft.parts.value).isEqualTo(before)
        assertThat(draft.uncertainParts.value).isEmpty()
    }
}

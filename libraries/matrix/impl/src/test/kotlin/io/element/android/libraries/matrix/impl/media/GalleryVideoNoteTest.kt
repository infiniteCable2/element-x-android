// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.libraries.matrix.impl.media

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.media.GalleryItemInfo
import io.element.android.libraries.matrix.api.media.OrderedMessagePart
import io.element.android.libraries.matrix.api.media.VideoInfo
import io.element.android.libraries.matrix.api.media.toGalleryExtraContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import org.junit.Test
import org.matrix.rustcomponents.sdk.GalleryItemInfo as RustItem
import java.io.File

class GalleryVideoNoteTest {
    @Test
    fun `native upload parameters preserve the video intent independently of the surrounding gallery`() {
        val info = VideoInfo(null, 48, 48, "video/mp4", null, null, null, null)
        val file = GalleryItemInfo.Video(File("attached.mp4"), info, null, caption = "Attached test clip")
        val note = file.copy(file = File("recorded.mp4"), caption = "Recorded test note", isVideoNote = true)
        val attached = file.map() as RustItem.Video
        val recorded = note.map() as RustItem.Video
        assertThat(attached.extraContentJson).isNull()
        assertThat(recorded.caption).isEqualTo("Recorded test note")
        val marker = Json.parseToJsonElement(requireNotNull(recorded.extraContentJson))
        assertThat(marker).isEqualTo(Json.parseToJsonElement("""{"io.github.infinitecable2.video_note":{}}"""))
        val singleImage = listOf(OrderedMessagePart.Text("Before"), OrderedMessagePart.Media(0), OrderedMessagePart.Text("After"))
        val twoVideos = listOf(OrderedMessagePart.Media(0), OrderedMessagePart.Media(1))
        val nativeExtensions = buildJsonObject {
            put("image", Json.parseToJsonElement(singleImage.toGalleryExtraContent(1)))
            put("videos", Json.parseToJsonElement(twoVideos.toGalleryExtraContent(2)))
            put("recorded", marker)
        }
        val output = File("build/reports/composer/native-upload-extensions.json")
        output.parentFile.mkdirs()
        output.writeText(nativeExtensions.toString())
    }
}

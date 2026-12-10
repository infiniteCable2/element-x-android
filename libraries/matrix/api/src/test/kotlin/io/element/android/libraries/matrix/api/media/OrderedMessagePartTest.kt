// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.libraries.matrix.api.media

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class OrderedMessagePartTest {
    @Test
    fun `only the marked video exposes a transcript including after edits`() {
        val note = """{"itemtype":"m.video","io.github.infinitecable2.video_note":{}}"""
        val gallery = """{"msgtype":"dm.filament.gallery","itemtypes":[{"itemtype":"m.video"},$note]}"""
        val event = """{"type":"m.room.message","content":{"m.new_content":$gallery}}"""
        val content = requireNotNull(roomMessageContent(event))
        assertThat(content.galleryVideoNotes(2)).containsExactly(1)
        assertThat(content.galleryVideoNotes(1)).isEmpty()
        val single = """{"type":"m.room.message","content":{"msgtype":"m.video","io.github.infinitecable2.video_note":{}}}"""
        assertThat(roomMessageContent(single)?.isVideoNote("msgtype")).isTrue()
        assertThat(roomMessageContent(single.replace("m.video", "m.image"))?.isVideoNote("msgtype")).isFalse()
        assertThat(roomMessageContent(single.replace(":{}", ":false"))?.isVideoNote("msgtype")).isFalse()
    }

    @Test
    fun `text stays between the corresponding media`() {
        val parts = listOf(OrderedMessagePart.Text("Before"), OrderedMessagePart.Media(0), OrderedMessagePart.Text("Middle"),
            OrderedMessagePart.Media(1), OrderedMessagePart.Media(2), OrderedMessagePart.Text("After"))
        assertThat(parts.toGalleryExtraContent(3)).isEqualTo(
            """{"io.openclaw.ordered_input.v1":{"parts":[{"text":"Before"},{"media":0},{"text":"Middle"},{"media":1},{"media":2},{"text":"After"}]}}"""
        )
    }

    @Test
    fun `the timeline restores the same interleaved parts or falls back to the gallery`() {
        val parts = listOf(OrderedMessagePart.Text("Before"), OrderedMessagePart.Media(0), OrderedMessagePart.Text("After"))
        val extension = parts.toGalleryExtraContent(1).removePrefix("{")
        val raw = """{"type":"m.room.message","content":{"msgtype":"dm.filament.gallery","itemtypes":[{}],$extension}"""
        assertThat(orderedPartsFromEvent(raw, 1)).isEqualTo(parts)
        assertThat(orderedPartsFromEvent(raw.replace("\"media\":0", "\"media\":1"), 1)).isNull()
        assertThat(orderedPartsFromEvent(raw.replace("m.room.message", "m.room.encrypted"), 1)).isNull()
        assertThat(orderedPartsFromEvent(raw, 2)).isNull()
    }

    @Test
    fun `partial reordered repeated or oversized sequences cannot leave the client`() {
        val first = OrderedMessagePart.Media(0)
        val second = OrderedMessagePart.Media(1)
        listOf(listOf(first), listOf(second, first), listOf(first, first), listOf(first, second, OrderedMessagePart.Text(" ")),
            List(33) { OrderedMessagePart.Text("part") } + listOf(first, second)).forEach { parts ->
            assertThat(runCatching { parts.toGalleryExtraContent(2) }.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        }
    }
}

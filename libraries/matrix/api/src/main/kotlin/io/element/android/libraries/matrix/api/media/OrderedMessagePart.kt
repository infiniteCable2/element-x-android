/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.libraries.matrix.api.media

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val VIDEO_NOTE_MARKER = "io.github.infinitecable2.video_note"

fun roomMessageContent(raw: String?): JsonObject? {
    if (raw == null) return null
    val event = try {
        Json.parseToJsonElement(raw) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    } ?: return null
    if (event["type"] != JsonPrimitive("m.room.message")) return null
    val content = event["content"] as? JsonObject ?: return null
    return content["m.new_content"] as? JsonObject ?: content
}

fun JsonObject.isVideoNote(typeKey: String): Boolean =
    this[typeKey] == JsonPrimitive("m.video") && this[VIDEO_NOTE_MARKER] is JsonObject

fun JsonObject.galleryVideoNotes(mediaCount: Int): Set<Int> {
    if (this["msgtype"] != JsonPrimitive("dm.filament.gallery")) return emptySet()
    val items = this["itemtypes"] as? JsonArray ?: return emptySet()
    if (items.size != mediaCount) return emptySet()
    return items.indices.filterTo(mutableSetOf()) { index -> (items[index] as? JsonObject)?.isVideoNote("itemtype") == true }
}

fun orderedPartsFromEvent(raw: String?, mediaCount: Int) = roomMessageContent(raw)?.orderedParts(mediaCount)

fun JsonObject.orderedParts(mediaCount: Int): List<OrderedMessagePart>? {
    if (mediaCount !in 1..16) return null
    val gallery = this
    if (gallery["msgtype"] != JsonPrimitive("dm.filament.gallery") || (gallery["itemtypes"] as? JsonArray)?.size != mediaCount) return null
    val extension = gallery["io.openclaw.ordered_input.v1"] as? JsonObject ?: return null
    val values = extension["parts"] as? JsonArray ?: return null
    if (values.size !in 1..32) return null
    var nextMedia = 0
    val parts = values.map { entry ->
        val item = entry as? JsonObject ?: return null
        if (item.size != 1) return null
        val text = item["text"] as? JsonPrimitive
        if (text != null && text.isString && text.content.isNotBlank()) {
            OrderedMessagePart.Text(text.content)
        } else {
            val index = item["media"] as? JsonPrimitive ?: return null
            if (index.isString || index.intOrNull != nextMedia) return null
            OrderedMessagePart.Media(nextMedia++)
        }
    }
    return parts.takeIf { nextMedia == mediaCount }
}

sealed interface OrderedMessagePart {
    data class Text(val text: String) : OrderedMessagePart
    data class Media(val index: Int) : OrderedMessagePart
}

fun List<OrderedMessagePart>.toGalleryExtraContent(mediaCount: Int): String {
    require(mediaCount in 1..16 && size in 1..32)
    var nextMedia = 0
    val parts = buildJsonArray {
        for (part in this@toGalleryExtraContent) {
            add(buildJsonObject {
                when (part) {
                    is OrderedMessagePart.Text -> {
                        require(part.text.isNotBlank())
                        put("text", part.text)
                    }
                    is OrderedMessagePart.Media -> {
                        require(part.index == nextMedia++)
                        put("media", part.index)
                    }
                }
            })
        }
    }
    require(nextMedia == mediaCount)
    return buildJsonObject {
        put("io.openclaw.ordered_input.v1", buildJsonObject { put("parts", parts) })
    }.toString()
}

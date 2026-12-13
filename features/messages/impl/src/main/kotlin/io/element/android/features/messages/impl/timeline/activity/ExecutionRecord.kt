// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import io.element.android.libraries.preferences.api.store.AssistantProgressWire
import io.element.android.libraries.preferences.api.store.ProgressQuery
import io.element.android.libraries.preferences.api.store.ProgressReply
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

internal enum class Evidence { REQUESTED, EFFECTIVE, STARTED, RESULT, OUTPUT, FINISHED, WARNING }
internal enum class Availability { OK, EXPIRED, DENIED, UNAVAILABLE }
internal class RecordLine(val kind: Evidence, val time: Long, val text: String, val masked: Boolean) {
    val fullyMasked get() = masked && text.trim() == "[redacted]"
}
internal class RecordPage(
    val status: Availability,
    val entries: List<RecordLine> = emptyList(),
    val next: Int? = null,
    val truncated: Boolean = false,
)

internal object ExecutionRecord {
    private val controls = Regex("""[\p{Cf}\p{Zl}\p{Zp}\x00-\x08\x0B-\x1F\x7F-\x9F]""")
    private val fields = setOf(
        "v", "kind", "room_id", "subscription_id", "request_event_id", "thread_id", "turn_id", "phase",
        "step_id", "detail_id", "offset", "status", "entries", "next_offset", "truncated",
    )
    private val entryFields = setOf("kind", "at_ms", "text", "masked")
    private val nonce = Regex("[0-9a-f]{32}")

    // The transport already verified the sender and binds the reply to its current subscription.
    fun decode(room: String, query: ProgressQuery, reply: ProgressReply): RecordPage? {
        if (reply.json.length > 20480 || reply.json.toByteArray().size > 20480) return null
        val obj = try {
            Json.parseToJsonElement(reply.json) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        if (!nonce.matches(reply.subscription) || !nonce.matches(query.nonce) || query.offset !in 0..127) return null
        if (obj.keys.any { it !in fields } || obj["v"] != JsonPrimitive(AssistantProgressWire.VERSION) || obj.text("kind") != "details_result" ||
            obj.text("room_id") != room || obj.text("subscription_id") != reply.subscription ||
            obj.text("request_event_id") != query.request || obj["thread_id"] != query.thread?.let(::JsonPrimitive) ||
            obj.text("turn_id") != query.turn || obj["phase"] != JsonPrimitive(query.phase) ||
            obj.text("step_id") != query.step || obj.text("detail_id") != query.nonce || obj["offset"] != JsonPrimitive(query.offset)
        ) return null
        val status = Availability.entries.firstOrNull { it.name.lowercase() == obj.text("status") } ?: return null
        if (status != Availability.OK) {
            if ("entries" in obj || "next_offset" in obj || "truncated" in obj) return null
            return RecordPage(status)
        }
        val entries = obj["entries"] as? JsonArray ?: return null
        if (entries.size > 8 || query.offset + entries.size > 128) return null
        val lines = entries.map { element ->
            val item = element as? JsonObject ?: return null
            if (item.keys.any { it !in entryFields } || ("masked" in item && item["masked"] != JsonPrimitive(true))) return null
            val kind = Evidence.entries.firstOrNull { it.name.lowercase() == item.text("kind") } ?: return null
            val time = (item["at_ms"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in 0..253402300799999L }
                ?: return null
            val text = item.text("text")?.takeIf { it.length in 1..1024 } ?: return null
            // Render control characters explicitly so direction overrides cannot disguise a command.
            val safe = controls.replace(text) { match -> "[U+" + match.value.first().code.toString(16).uppercase().padStart(4, '0') + "]" }
            RecordLine(kind, time, safe, "masked" in item)
        }
        if ("truncated" in obj && obj["truncated"] != JsonPrimitive(true)) return null
        val next = if ("next_offset" in obj) {
            val expected = query.offset + lines.size
            if (lines.isEmpty() || expected > 127 || obj["next_offset"] != JsonPrimitive(expected)) return null
            expected
        } else null
        return RecordPage(status, lines, next, "truncated" in obj)
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

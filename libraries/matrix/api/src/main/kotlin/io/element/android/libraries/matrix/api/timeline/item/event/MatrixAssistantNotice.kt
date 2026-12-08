/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.api.timeline.item.event

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

sealed interface MatrixAssistantNotice {
    data class Question(val id: String) : MatrixAssistantNotice
    data class Result(val id: String, val kind: String, val state: String, val originalEventId: String) : MatrixAssistantNotice

    companion object {
        const val QUESTION_KEY = "com.openclaw.question"

        fun fromEventJson(raw: String): MatrixAssistantNotice? {
            if (raw.length > 65_536) return null
            if (MatrixApprovalRequest.EVENT_TYPE in raw) MatrixApprovalRequest.fromEventJson(raw)?.let { return it }
            if (QUESTION_KEY !in raw && MatrixApprovalRequest.EVENT_TYPE !in raw) return null
            val event = try {
                Json.parseToJsonElement(raw) as? JsonObject
            } catch (_: SerializationException) {
                null
            } ?: return null
            val content = event["content"] as? JsonObject ?: return null
            return when (event.text("type")) {
                "m.room.message" -> {
                    val data = content[QUESTION_KEY] as? JsonObject ?: return null
                    if (data["version"] != JsonPrimitive(1) || data.text("type") != "question.request") return null
                    data.text("id")?.takeIf { it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= 128 }?.let(::Question)
                }
                MatrixApprovalRequest.EVENT_TYPE -> {
                    if (content["version"] != JsonPrimitive(1) || content.text("type") != "approval.result") return null
                    val id = content.text("id")?.takeIf { it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= 128 } ?: return null
                    val state = content.text("state")?.takeIf { it in setOf("allowed", "denied", "expired", "cancelled") } ?: return null
                    val kind = content.text("kind")?.takeIf { it in setOf("exec", "plugin", "system-agent") } ?: return null
                    val relation = content["m.relates_to"] as? JsonObject ?: return null
                    val original = relation.text("event_id")?.takeIf { it.startsWith('$') && it.length > 1 } ?: return null
                    if (relation.text("rel_type") == "m.reference") Result(id, kind, state, original) else null
                }
                else -> null
            }
        }

        private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

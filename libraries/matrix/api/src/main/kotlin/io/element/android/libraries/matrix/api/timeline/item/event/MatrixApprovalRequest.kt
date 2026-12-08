/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.api.timeline.item.event

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Display data from a Matrix event. The Gateway supplies the authoritative decision state. */
data class MatrixApprovalRequest(
    val id: String,
    val kind: String,
    val title: String,
    val description: String?,
    val commandText: String?,
    val agentId: String?,
    val target: String?,
    val expiresAtMillis: Long,
    val allowedDecisions: List<ApprovalDecision>,
) : MatrixAssistantNotice {
    companion object {
        const val EVENT_TYPE = "com.openclaw.approval"

        fun fromEventJson(raw: String): MatrixApprovalRequest? {
            if (!raw.contains(EVENT_TYPE) || raw.length > 65_536) return null
            val event = try {
                Json.parseToJsonElement(raw) as? JsonObject
            } catch (_: SerializationException) {
                null
            } ?: return null
            val content = event["content"] as? JsonObject ?: return null
            val metadata = when (event.string("type")) {
                "m.room.message" -> content[EVENT_TYPE] as? JsonObject
                EVENT_TYPE -> content
                else -> null
            } ?: return null
            return fromMetadata(metadata)
        }

        private fun fromMetadata(data: JsonObject): MatrixApprovalRequest? {
            if (data.number("version") != 1L || data.string("type") != "approval.request" || data.string("state") != "pending") return null
            val kind = data.string("kind")?.takeIf { it in setOf("exec", "plugin", "system-agent") } ?: return null
            val id = data.string("id")?.takeIf { it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= 128 } ?: return null
            val title = data.string("title")?.takeIf { it.isNotBlank() } ?: return null
            val expiry = data.number("expiresAtMs")?.takeIf { it > 0 } ?: return null
            val command = data.string("commandText")
            if (kind == "exec" && command.isNullOrBlank()) return null
            val options = data["allowedDecisions"] as? JsonArray ?: return null
            if (options.size !in 1..ApprovalDecision.entries.size) return null
            val decisions = options.map { option ->
                val key = (option as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                ApprovalDecision.entries.firstOrNull { it.wireValue == key } ?: return null
            }
            if (decisions.distinct().size != decisions.size) return null
            return MatrixApprovalRequest(
                id,
                kind,
                title,
                data.string("description"),
                command,
                data.string("agentId"),
                data.string("nodeId") ?: data.string("host"),
                expiry,
                decisions
            )
        }

        private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
    }
}

enum class ApprovalDecision(val wireValue: String) {
    AllowOnce("allow-once"),
    AllowAlways("allow-always"),
    Deny("deny"),
}

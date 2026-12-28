/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.api

import io.element.android.libraries.matrix.api.timeline.item.event.ApprovalDecision
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** A short-lived authenticated operator session for exactly one Gateway and device. */
interface AssistantOperatorSession {
    /** Routing hint from the verified transport. Does not authorize a channel or user. */
    val channelAccountId: String? get() = null
    val operatorId: String? get() = null
    val gatewayVersion: String? get() = null
    val controlUiUrl: String? get() = null
    val pairingRequestScope: String? get() = null
    /** The current hello grants personal setup for this phone, not general pairing administration. */
    val personalNodeSetup: Boolean get() = false
    val canRequestPairingAccess: Boolean get() = pairingRequestScope != null
    suspend fun requestPairingAccess(): Unit = error("Scope upgrade unavailable")
    val methods: Set<String>
    suspend fun request(method: String, parameters: JsonObject): JsonElement
}

enum class ApprovalKind(val wireValue: String, val listMethod: String) {
    Exec("exec", "exec.approval.list"),
    Plugin("plugin", "plugin.approval.list"),
    SystemAgent("system-agent", "openclaw.approval.list"),
}

data class ApprovalRef(val id: String, val kind: ApprovalKind)

sealed interface ApprovalReview {
    val ref: ApprovalRef

    data class Pending(
        override val ref: ApprovalRef,
        val expiresAtMillis: Long,
        val title: String?,
        val description: String?,
        val command: String?,
        val detail: String?,
        val warning: String?,
        val target: String?,
        val agentId: String?,
        val scope: JsonObject?,
        val streamProposal: JsonObject?,
        val options: List<ApprovalDecision>,
        val externallyResolved: Set<ApprovalDecision>,
        val externalLabel: String?,
        val canDecide: Boolean = true,
        val actor: String? = null,
        val plugin: String? = null,
        val tool: String? = null,
        val severity: String? = null,
        val proposalHash: String? = null,
    ) : ApprovalReview

    data class Closed(
        override val ref: ApprovalRef,
        val status: Status,
        val decision: ApprovalDecision?,
        val resolver: String?,
    ) : ApprovalReview

    enum class Status { Allowed, Denied, Expired, Cancelled }
}

internal fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

private fun JsonArray.decisions(): List<ApprovalDecision> = map { item ->
    ApprovalDecision.entries.single { it.wireValue == (item as? JsonPrimitive)?.takeIf { it.isString }?.content }
}.also { require(it.isNotEmpty() && it.size == it.distinct().size) }

/** The list is discovery-only. Only approval.get/resolve carry the reviewer's projection. */
class ApprovalReviewer(private val session: AssistantOperatorSession) {
    suspend fun list(): List<ApprovalRef> = buildList {
        for (kind in ApprovalKind.entries) {
            if (kind.listMethod !in session.methods) continue
            val rows = session.request(kind.listMethod, buildJsonObject {}) as JsonArray
            for (row in rows) {
                val id = requireNotNull((row as JsonObject).string("id")).also { require(it.isNotBlank()) }
                add(ApprovalRef(id, kind))
            }
        }
    }.distinct()

    suspend fun get(ref: ApprovalRef): ApprovalReview {
        val result = session.request("approval.get", buildJsonObject { put("id", ref.id) }) as JsonObject
        return decode(ref, result.getValue("approval") as JsonObject)
    }

    suspend fun resolve(pending: ApprovalReview.Pending, choice: ApprovalDecision): ApprovalReview.Closed {
        require(pending.canDecide && choice in pending.options && choice !in pending.externallyResolved)
        val result = session.request("approval.resolve", buildJsonObject {
            put("id", pending.ref.id)
            put("kind", pending.ref.kind.wireValue)
            put("decision", choice.wireValue)
        }) as JsonObject
        return decode(pending.ref, result.getValue("approval") as JsonObject) as ApprovalReview.Closed
    }

    private fun decode(ref: ApprovalRef, record: JsonObject): ApprovalReview {
        require(record.string("id") == ref.id)
        val presentation = record.getValue("presentation") as JsonObject
        require(presentation.string("kind") == ref.kind.wireValue)
        val status = record.string("status")
        if (status != "pending") {
            val closed = ApprovalReview.Status.entries.single { it.name.lowercase() == status }
            val decision = record.string("decision")?.let { value -> ApprovalDecision.entries.single { it.wireValue == value } }
            require(
                when (closed) {
                ApprovalReview.Status.Allowed -> decision == ApprovalDecision.AllowOnce || decision == ApprovalDecision.AllowAlways
                ApprovalReview.Status.Denied -> decision == ApprovalDecision.Deny
                ApprovalReview.Status.Expired, ApprovalReview.Status.Cancelled -> decision == null
            }
            )
            return ApprovalReview.Closed(ref, closed, decision, (record["resolver"] as? JsonObject)?.string("id"))
        }
        val choices = (presentation.getValue("allowedDecisions") as JsonArray).decisions()
        val external = presentation["externalResolution"]?.let { it as JsonObject }
        val externalOptions = external?.let { (it.getValue("decisions") as JsonArray).decisions().toSet() }.orEmpty()
        require(ApprovalDecision.Deny in choices && ApprovalDecision.Deny !in externalOptions && choices.containsAll(externalOptions))
        val command = presentation.string("commandText")
        val description = presentation.string("description")
        val title = presentation.string("title")
        if (ref.kind == ApprovalKind.Exec) require(!command.isNullOrBlank()) else require(!description.isNullOrBlank() && !title.isNullOrBlank())
        return ApprovalReview.Pending(
            ref = ref,
            expiresAtMillis = requireNotNull(record.number("expiresAtMs")),
            title = title,
            description = description,
            command = command,
            detail = presentation.string("detail") ?: presentation.string("commandPreview"),
            warning = presentation.string("warningText") ?: presentation.string("severity"),
            target = presentation.string("nodeId") ?: presentation.string("host"),
            agentId = presentation.string("agentId"),
            scope = presentation["scope"]?.let { it as JsonObject },
            streamProposal = presentation["streamProposal"]?.let { it as JsonObject },
            options = choices,
            externallyResolved = externalOptions,
            externalLabel = external?.string("label"),
            actor = (record["turnActor"] as? JsonObject)?.string("label"),
            plugin = presentation.string("pluginId"),
            tool = presentation.string("toolName"),
            severity = presentation.string("severity"),
            proposalHash = presentation.string("proposalHash"),
            canDecide = "canDecide" !in record || record["canDecide"] == JsonPrimitive(true),
        )
    }
}

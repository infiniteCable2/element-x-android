/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val MANAGEMENT_NODES = "users.management.nodes"
private val fingerprint = Regex("[0-9a-f]{64}")
internal fun nodeFingerprint(input: String): String? =
    input.filterNot { it == ' ' || it == '\n' || it == '\r' }.lowercase().takeIf(fingerprint::matches)

internal enum class NodeAction(val wire: String) {
    Assign("assign"), Withdraw("withdraw"), Link("link"), Unlink("unlink");

    val isBinding get() = this == Link || this == Unlink
}

internal enum class ProfileBinding { Available, Linked }
internal data class AssignedNode(val id: String, val expiresAt: Long?, val binding: ProfileBinding? = null)
internal data class NodeChoice(val id: String, val action: NodeAction)
internal data class NodeImpact(val provider: String, val grants: Set<AgentGrant>)
internal class NodeDirectory(val person: MemberRole, val entries: List<AssignedNode>) {
    val canAssign = MatrixOperatorConnection.PERSONAL_PAIRING in person.scopes
    val select = CompletableDeferred<NodeChoice?>()
}

internal class NodeConfirmation(
    val person: MemberRole,
    val choice: NodeChoice,
    val planId: String,
    val expiresAt: Long?,
    val unlistedFullPairing: Boolean,
    val affected: List<NodeImpact> = emptyList(),
) {
    val approve = CompletableDeferred<Boolean>()
}

internal class NodeReadback(plan: NodeConfirmation, session: AssistantOperatorSession) :
    MemberReadback(
        plan.person,
        session,
        MANAGEMENT_NODES,
        if (plan.choice.action.isBinding) R.string.binding_recheck else R.string.assign_recheck,
        R.string.assign_list_unavailable,
    ) {
    private val expected = AssignedNode(plan.choice.id, plan.expiresAt)
    private val action = plan.choice.action

    override suspend fun read(session: AssistantOperatorSession): Int = when {
        !matches(session) -> R.string.assign_changed
        action == NodeAction.Link -> R.string.binding_present
        action == NodeAction.Unlink -> R.string.binding_absent
        action == NodeAction.Withdraw -> R.string.assign_absent
        else -> R.string.assign_present
    }

    suspend fun matches(session: AssistantOperatorSession, now: () -> Long = System::currentTimeMillis): Boolean {
        val person = resolve(session) ?: return false
        val current = MemberNodes(session).load(person, includeBindings = action.isBinding).entries.singleOrNull { it.id == expected.id }
        return when (action) {
            NodeAction.Assign -> current?.expiresAt == expected.expiresAt && checkNotNull(expected.expiresAt) > now()
            NodeAction.Withdraw -> current?.expiresAt == null
            NodeAction.Link -> current?.binding == ProfileBinding.Linked
            NodeAction.Unlink -> current?.binding != ProfileBinding.Linked
        }
    }
}

private fun JsonObject.nodeExpiry(): Long {
    val value = getValue("expiresAtMs") as JsonPrimitive
    check(!value.isString)
    return checkNotNull(value.longOrNull).also { check(it > 0) }
}

internal class MemberNodes(private val session: AssistantOperatorSession) {
    private var directory: NodeDirectory? = null
    private var confirmation: NodeConfirmation? = null

    suspend fun load(person: MemberRole, includeBindings: Boolean = true): NodeDirectory {
        directory = null
        confirmation = null
        check(MANAGEMENT_NODES in session.methods)
        val member = checkNotNull(person.existing)
        val entries = linkedMapOf<String, AssignedNode>()
        var cursor: String? = null
        do {
            val page = session.request(MANAGEMENT_NODES, buildJsonObject {
                put("operation", "list")
                if (includeBindings) put("includeBindings", true)
                put("reviewId", member.reviewId)
                cursor?.let { put("after", it) }
            }) as JsonObject
            check(page.keys.all { it == "entries" || it == "next" })
            val rows = page.getValue("entries") as JsonArray
            check(rows.size <= 8 && entries.size + rows.size <= 1024)
            check(rows.isNotEmpty() || (cursor == null && "next" !in page))
            for (row in rows) {
                check(row is JsonObject && row.keys.all { it in setOf("deviceId", "expiresAtMs", "binding") })
                val id = row.inventoryText("deviceId")
                val expiry = if ("expiresAtMs" in row) row.nodeExpiry() else null
                val binding = if ("binding" in row) {
                    check(includeBindings)
                    when (row.inventoryText("binding")) {
                        "available" -> ProfileBinding.Available
                        "linked" -> ProfileBinding.Linked
                        else -> error("Unknown binding")
                    }
                } else null
                check(expiry != null || binding == ProfileBinding.Linked)
                check(fingerprint.matches(id) && entries.put(id, AssignedNode(id, expiry, binding)) == null)
            }
            cursor = if ("next" in page) page.inventoryText("next").also {
                check(rows.isNotEmpty() && entries.keys.last() == it)
            } else null
        } while (cursor != null)
        return NodeDirectory(person, entries.values.toList()).also { directory = it }
    }

    suspend fun preview(choice: NodeChoice): NodeConfirmation {
        val form = checkNotNull(directory)
        confirmation = null
        val existing = form.entries.singleOrNull { it.id == choice.id }
        check(fingerprint.matches(choice.id))
        check(
            when (choice.action) {
                NodeAction.Assign -> form.canAssign && existing == null
                NodeAction.Withdraw -> existing?.expiresAt != null
                NodeAction.Link -> form.canAssign && existing?.binding == ProfileBinding.Available
                NodeAction.Unlink -> existing?.binding == ProfileBinding.Linked
            }
        )
        val reviewId = checkNotNull(form.person.existing).reviewId
        val action = choice.action.wire
        val response = session.request(MANAGEMENT_NODES, buildJsonObject {
            put("operation", "preview")
            put("reviewId", reviewId)
            put("action", action)
            put("deviceId", choice.id)
        }) as JsonObject
        check(response.inventoryText("reviewId") == reviewId && response.inventoryText("action") == action)
        check(response.inventoryText("deviceId") == choice.id)
        if (choice.action.isBinding) {
            check(response.keys == setOf("reviewId", "action", "deviceId", "planId", "affected"))
            val rows = response.getValue("affected") as JsonArray
            check(rows.size <= 16)
            val providers = mutableSetOf<String>()
            val affected = rows.map { row ->
                check(row is JsonObject && row.keys == setOf("provider", "agentGrants"))
                val provider = row.inventoryText("provider")
                check(provider.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}")) && providers.add(provider))
                NodeImpact(provider, checkNotNull(row.agentGrants()))
            }
            return NodeConfirmation(
                form.person, choice, response.inventoryText("planId"), null, false, affected,
            ).also { confirmation = it }
        }
        val expiresAt = response.nodeExpiry()
        check(existing == null || existing.expiresAt == expiresAt)
        return NodeConfirmation(
            form.person, choice, response.inventoryText("planId"), expiresAt, response.inventoryFlag("unlistedFullPairing"),
        ).also { confirmation = it }
    }

    suspend fun apply(plan: NodeConfirmation) {
        check(confirmation === plan)
        directory = null
        confirmation = null
        val id = checkNotNull(plan.person.existing).reviewId
        val result = session.request(MANAGEMENT_NODES, buildJsonObject {
            put("operation", "apply")
            put("reviewId", id)
            put("planId", plan.planId)
        })
        check(result == buildJsonObject {
            put("reviewId", id)
            put("planId", plan.planId)
            put("applied", true)
        })
    }
}

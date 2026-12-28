/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val PERSONAL_AGENT = "users.enrollment.agent"
internal val personalAgentIdPattern = Regex("personal-[0-9a-f]{32}")

private fun agentScopes(pairing: Boolean) = buildList {
    if (pairing) add(MatrixOperatorConnection.PERSONAL_PAIRING)
    add("operator.read")
}

internal data class AgentProposal(val name: String, val id: String, val pairing: Boolean = false) {
    val scopes get() = agentScopes(pairing)
}
internal data class AgentReceipt(
    val proposal: AgentProposal,
    val state: State,
    val currentName: String = proposal.name,
) {
    enum class State { Configured, Unconfirmed, CheckConfig }

    fun matchingRole(options: List<MemberRole>): MemberRole {
        check(state == State.Configured)
        return options.single {
            it.existing == null && it.name == proposal.id && it.agent == proposal.id && it.scopes == proposal.scopes
        }
    }
}

/** Only an offer received on this connection can be submitted. Status never resumes a write. */
internal class PersonalAgentSetup(private val session: AssistantOperatorSession) {
    private var offered: AgentProposal? = null
    private var submitted = false

    suspend fun status(expected: AgentProposal? = null): AgentReceipt? {
        val result = call(buildJsonObject { put("operation", "status") })
        if (result == buildJsonObject { put("status", "none") }) return null
        // Match a lost reply against the original proposal, never against a later display name.
        val checked = receipt(JsonObject(result - "currentName"))
        val current = result["currentName"]?.let {
            check(checked.state == AgentReceipt.State.Configured)
            val label = it as JsonPrimitive
            check(label.isString && validAgentName(label.content) && label.content != checked.proposal.name)
            checked.copy(currentName = label.content)
        } ?: checked
        return current.takeIf { expected == null || current.proposal == expected }
    }

    // A directory match is evidence for review only. Never convert it into a completed receipt.
    suspend fun inspect(receipt: AgentReceipt): Pair<ManagementDirectory, AgentImpact>? {
        check(receipt.state != AgentReceipt.State.Configured && canInspect(session.methods))
        check(status(receipt.proposal) == receipt)
        val snapshot = readManagementDirectory(session)
        val agent = snapshot.agents.singleOrNull { it.id == receipt.proposal.id } ?: return null
        return snapshot to readAgentImpact(session, agent)
    }

    suspend fun preview(name: String, pairing: Boolean = false): AgentProposal {
        check(!submitted && validAgentName(name))
        offered = null
        val proposal = proposal(call(buildJsonObject {
            put("operation", "preview")
            put("name", name)
            put("scopes", JsonArray(agentScopes(pairing).map(::JsonPrimitive)))
        }))
        check(proposal.name == name && proposal.pairing == pairing)
        offered = proposal
        return proposal
    }

    suspend fun create(choice: AgentProposal): AgentReceipt {
        check(!submitted && choice === offered)
        submitted = true
        offered = null
        val result = receipt(call(buildJsonObject {
            put("operation", "apply")
            put("agentId", choice.id)
        }))
        check(result.proposal == choice)
        return result
    }

    private suspend fun call(input: JsonObject): JsonObject {
        check(PERSONAL_AGENT in session.methods)
        return session.request(PERSONAL_AGENT, input) as JsonObject
    }

    private fun receipt(result: JsonObject): AgentReceipt {
        val state = when (result["status"]) {
            JsonPrimitive("configured") -> AgentReceipt.State.Configured
            JsonPrimitive("unconfirmed") -> AgentReceipt.State.Unconfirmed
            JsonPrimitive("check_config") -> AgentReceipt.State.CheckConfig
            else -> error("Invalid setup receipt")
        }
        return AgentReceipt(proposal(JsonObject(result - "status")), state)
    }

    private fun proposal(data: JsonObject): AgentProposal {
        check(data.keys == setOf("agentId", "name", "role", "scopes", "toolsEnabled"))
        val id = data.getValue("agentId") as JsonPrimitive
        val name = data.getValue("name") as JsonPrimitive
        check(id.isString && personalAgentIdPattern.matches(id.content) && data["role"] == id)
        check(name.isString && validReceiptName(name.content))
        check(data["toolsEnabled"] == JsonPrimitive(false))
        val scopes = data.personalScopes("scopes")
        val plan = AgentProposal(name.content, id.content, MatrixOperatorConnection.PERSONAL_PAIRING in scopes)
        check(plan.scopes == scopes)
        return plan
    }

    companion object {
        fun canInspect(methods: Set<String>) = PERSONAL_AGENT in methods && MANAGEMENT_DIRECTORY in methods && MANAGEMENT_IMPACT in methods
    }
}

private fun validReceiptName(name: String) = name.length <= 80 && MemberDraft.validName(name)

internal fun validAgentName(name: String) = validReceiptName(name) &&
    "  " !in name && "\${" !in name && name.none { it.isWhitespace() && it != ' ' }

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val MANAGEMENT_AGENT_REMOVAL = "users.management.agentRemoval"

internal class AgentRetirement(
    val impact: AgentImpact,
    val reasons: List<Int>,
    private var plan: String?,
    val personalRoles: List<String> = emptyList(),
) {
    val approve = CompletableDeferred<Boolean>()

    suspend fun apply(link: AssistantOperatorSession): Boolean {
        check(reasons.isEmpty() && MANAGEMENT_AGENT_REMOVAL in link.methods)
        val id = checkNotNull(plan)
        plan = null
        val reply = link.request(MANAGEMENT_AGENT_REMOVAL, buildJsonObject {
            put("operation", "apply")
            put("agentId", impact.agent.id)
            put("planId", id)
            if (personalRoles.isNotEmpty()) put("removePersonalRoles", true)
        }) as JsonObject
        check(reply.keys == setOf("agentId", "planId", "outcome"))
        check(reply["agentId"] == JsonPrimitive(impact.agent.id) && reply["planId"] == JsonPrimitive(id))
        return when (reply["outcome"]) {
            JsonPrimitive("removed") -> true
            JsonPrimitive("check") -> false
            else -> error("Unconfirmed removal")
        }
    }
}

internal suspend fun previewAgentRetirement(link: AssistantOperatorSession, agent: ManagementDirectory.Agent): AgentRetirement {
    check(MANAGEMENT_AGENT_REMOVAL in link.methods)
    val row = link.request(MANAGEMENT_AGENT_REMOVAL, buildJsonObject {
        put("operation", "preview")
        put("agentId", agent.id)
    }) as JsonObject
    val impact = parseAgentImpact(row.getValue("impact") as JsonObject, agent)
    val reasons = (row.getValue("blocked") as JsonArray).map {
        when (it) {
            JsonPrimitive("references") -> R.string.screen_retire_references
            JsonPrimitive("protected") -> R.string.screen_retire_protected
            JsonPrimitive("storage") -> R.string.screen_retire_storage
            JsonPrimitive("active") -> R.string.screen_retire_active
            JsonPrimitive("journal") -> R.string.screen_retire_journal
            JsonPrimitive("unavailable") -> R.string.screen_retire_unavailable
            else -> error("Unknown removal restriction")
        }
    }
    check(reasons.distinct().size == reasons.size)
    if (reasons.isNotEmpty()) {
        check(row.keys == setOf("impact", "blocked"))
        return AgentRetirement(impact, reasons, null)
    }
    val roles = reviewedPersonalRoles(row, impact)
    val plan = row.getValue("planId") as JsonPrimitive
    check(plan.isString && ENROLLMENT_REVIEW_ID.matches(plan.content))
    return AgentRetirement(impact, reasons, plan.content, roles)
}

private fun reviewedPersonalRoles(row: JsonObject, impact: AgentImpact): List<String> {
    val required = setOf("impact", "blocked", "planId")
    if (impact.roles == 0) {
        check(row.keys == required)
        return emptyList()
    }
    check(row.keys == required + "personalRoles")
    val id = impact.agent.id
    check(personalAgentIdPattern.matches(id))
    val ids = when (impact.roles) {
        1 -> listOf(id)
        2 -> listOf(id, "$id-read")
        else -> error("Unexpected role count")
    }
    check(row["personalRoles"] == JsonArray(ids.map { JsonPrimitive(it) }))
    return ids
}

@Composable
internal fun AgentRetirementFields(review: AgentRetirement) {
    val agent = review.impact.agent
    Text(stringResource(R.string.screen_retire_title, agent.name ?: agent.id))
    if (agent.name != null && agent.name != agent.id) Text(agent.id)
    TextButton(onClick = { review.approve.complete(false) }) { Text(stringResource(R.string.screen_retire_cancel)) }
    review.reasons.forEach { Text(stringResource(it)) }
    AgentImpactFields(review.impact)
    if (review.reasons.isEmpty()) {
        Text(stringResource(R.string.screen_retire_effect))
        val confirmation = if (review.personalRoles.isEmpty()) {
            R.string.screen_retire_apply
        } else {
            Text(stringResource(R.string.screen_retire_roles))
            review.personalRoles.forEach { Text(it) }
            R.string.screen_retire_apply_roles
        }
        var typed by remember(review) { mutableStateOf("") }
        OutlinedTextField(
            value = typed,
            onValueChange = { typed = it.take(65) },
            singleLine = true,
            label = { Text(stringResource(R.string.screen_retire_id, agent.id)) },
        )
        Button(enabled = typed == agent.id, onClick = { review.approve.complete(true) }) {
            Text(stringResource(confirmation))
        }
    }
}

@PreviewsDayNight
@Composable
private fun AgentRemovalPreview() {
    ElementPreview { Column { AgentRetirementFields(retirementExample(false)) } }
}

@PreviewsDayNight
@Composable
private fun AgentBlockedPreview() {
    ElementPreview { Column { AgentRetirementFields(retirementExample(true)) } }
}

@PreviewsDayNight
@Composable
private fun PersonalAgentRemovalPreview() {
    val id = "personal-" + "a".repeat(32)
    val impact = retirementExample(false).impact.copy(
        agent = ManagementDirectory.Agent(id, "Demo", null, "agent"),
        roles = 2,
    )
    val review = AgentRetirement(impact, emptyList(), null, listOf(id, "$id-read"))
    ElementPreview { Column { AgentRetirementFields(review) } }
}

private fun retirementExample(blocked: Boolean): AgentRetirement {
    val impact = AgentImpact(
        agent = ManagementDirectory.Agent("demo", "Demo", null, "default"),
        sole = false, system = false, talk = false, roles = if (blocked) 1 else 0, wildcardRoles = 0,
        profiles = 0, pendingProfiles = 0, suspendedProfiles = 0, routes = 0, setup = 0, extensions = 0,
        inventory = AgentImpact.Inventory(0, 0, 0), jobs = AgentImpact.Jobs(1, 0), sessions = 2,
        operations = 0, enrollments = 0, storage = AgentImpact.Storage(false, false),
        execution = AgentImpact.Execution(0, 0, 0), configuration = AgentImpact.Configuration.Comparison(true, true),
    )
    return AgentRetirement(impact, if (blocked) listOf(R.string.screen_retire_references) else emptyList(), null)
}

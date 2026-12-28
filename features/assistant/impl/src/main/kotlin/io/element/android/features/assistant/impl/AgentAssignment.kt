/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.annotation.StringRes
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal const val MANAGEMENT_ASSIGNMENT = "users.management.assignment"

internal class AgentAssignment private constructor(
    private val session: AssistantOperatorSession,
    val person: ManagementDirectory.Person,
    val choices: List<MemberRole>,
    private val directoryNames: Map<String, String?>,
) {
    class Preview(val id: String, val target: MemberRole, val others: Int, val impact: ProfileImpact)
    val choose = CompletableDeferred<MemberRole?>()
    val confirm = CompletableDeferred<Boolean>()
    var preview: Preview? = null
        private set

    // Labels come from the already displayed directory. Choices and confirmation always use the gateway IDs.
    fun directoryName(id: String): String? = directoryNames[id]?.takeIf { it.isNotBlank() && it != id }

    companion object {
        suspend fun read(
            link: AssistantOperatorSession,
            person: ManagementDirectory.Person,
            agents: List<ManagementDirectory.Agent> = emptyList(),
        ): AgentAssignment {
            check(MANAGEMENT_ASSIGNMENT in link.methods && person.canManageMember())
            val choices = readMemberRoles(existing = false) { after ->
                link.request(MANAGEMENT_ASSIGNMENT, buildJsonObject {
                    put("operation", "options")
                    put("profileId", person.id)
                    put("updatedAt", person.updatedAt)
                    after?.let { put("after", it) }
                }) as JsonObject
            }
            check(choices.all { it.agent != person.agents?.single() && it.name != person.role })
            return AgentAssignment(link, person, choices, agents.associate { it.id to it.name })
        }
    }

    suspend fun review(target: MemberRole) {
        check(preview == null && choices.any { it === target } && !confirm.isCompleted)
        val row = session.request(MANAGEMENT_ASSIGNMENT, buildJsonObject {
            put("operation", "preview")
            put("profileId", person.id)
            put("updatedAt", person.updatedAt)
            put("role", target.name)
            put("agentId", target.agent)
        }) as JsonObject
        check(row.keys == setOf("reviewId", "fromAgentId", "fromRole", "agentId", "role", "scopes", "otherProfiles", "impact"))
        check(row.identifier("fromAgentId") == person.agents?.single() && row.identifier("fromRole") == person.role)
        check(row.identifier("agentId") == target.agent && row.identifier("role") == target.name)
        check(row.personalScopes("scopes") == target.scopes)
        val id = row.identifier("reviewId").also { check(ENROLLMENT_REVIEW_ID.matches(it)) }
        val count = row.getValue("otherProfiles") as JsonPrimitive
        check(!count.isString)
        val others = checkNotNull(count.intOrNull).also { check(it >= 0) }
        preview = Preview(id, target, others, parseProfileImpact(row.getValue("impact") as JsonObject, person))
    }

    suspend fun apply() {
        val plan = checkNotNull(preview)
        preview = null
        check(confirm.isCompleted && confirm.await() && MANAGEMENT_ASSIGNMENT in session.methods)
        val response = session.request(MANAGEMENT_ASSIGNMENT, buildJsonObject {
            put("operation", "apply")
            put("reviewId", plan.id)
            put("role", plan.target.name)
            put("agentId", plan.target.agent)
            put("acceptExistingAccess", true)
        })
        check(response == buildJsonObject {
            put("reviewId", plan.id)
            put("profileId", person.id)
            put("role", plan.target.name)
            put("agentId", plan.target.agent)
        })
    }
}

@Composable
private fun AssignmentAgent(@StringRes label: Int, id: String, form: AgentAssignment) {
    val name = form.directoryName(id)
    ManagementField(label, name ?: id)
    if (name != null) Text(id)
}

@Composable
internal fun AgentAssignmentFields(form: AgentAssignment) {
    val plan = form.preview
    ManagementField(R.string.screen_member_name, checkNotNull(form.person.name))
    ManagementField(R.string.screen_management_profile, form.person.id)
    AssignmentAgent(R.string.screen_member_agent, checkNotNull(form.person.agents).single(), form)
    ManagementField(R.string.roles_current, checkNotNull(form.person.role))
    if (plan == null) {
        Text(stringResource(if (form.choices.isEmpty()) R.string.assignment_empty else R.string.assignment_hint))
        for (row in form.choices) {
            HorizontalDivider()
            AssignmentAgent(R.string.device_agent_next, row.agent, form)
            ManagementField(R.string.roles_next, row.name)
            TextButton(onClick = { form.choose.complete(row) }) { Text(stringResource(R.string.assignment_preview)) }
        }
        TextButton(onClick = { form.choose.complete(null) }) { Text(stringResource(android.R.string.cancel)) }
    } else {
        HorizontalDivider()
        AssignmentAgent(R.string.device_agent_next, plan.target.agent, form)
        ManagementField(R.string.roles_next, plan.target.name)
        plan.target.scopes.forEach { Text(stringResource(scopeLabel(it))) }
        ManagementField(R.string.assignment_other, plan.others.toString())
        Text(stringResource(R.string.assignment_privacy))
        ProfileImpactFields(plan.impact)
        if (plan.impact.configuration?.inventories != 0) {
            Text(stringResource(R.string.profile_config_switch))
        }
        Text(stringResource(R.string.assignment_effect))
        Button(onClick = { form.confirm.complete(true) }) {
            Text(stringResource(if (plan.others > 0) R.string.assignment_shared else R.string.assignment_apply))
        }
        TextButton(onClick = { form.confirm.complete(false) }) { Text(stringResource(android.R.string.cancel)) }
    }
}
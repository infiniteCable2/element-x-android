/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class AgentImpact(
    val agent: ManagementDirectory.Agent,
    val sole: Boolean,
    val system: Boolean,
    val talk: Boolean,
    val roles: Int,
    val wildcardRoles: Int,
    val profiles: Int,
    val pendingProfiles: Int,
    val suspendedProfiles: Int,
    val routes: Int,
    val setup: Int,
    val extensions: Int,
    val inventory: Inventory?,
    val jobs: Jobs?,
    val sessions: Int?,
    val operations: Int,
    val enrollments: Int,
    val storage: Storage,
    val execution: Execution?,
    val configuration: Configuration?,
) {
    sealed interface Configuration {
        data object EntryChanged : Configuration
        data object RuntimeChanged : Configuration
        data class Comparison(val nameMatches: Boolean, val modelMatches: Boolean?) : Configuration
    }

    data class Inventory(val inventories: Int, val grants: Int, val diagnosticViewers: Int)
    data class Jobs(val total: Int, val enabled: Int)
    data class Storage(val auth: Boolean?, val sessions: Boolean?)
    data class Execution(val policies: Int, val allowlist: Int, val mcpTools: Int)
}

internal suspend fun readAgentImpact(link: AssistantOperatorSession, agent: ManagementDirectory.Agent): AgentImpact {
    check(MANAGEMENT_IMPACT in link.methods)
    val row = link.request(MANAGEMENT_IMPACT, buildJsonObject { put("agentId", agent.id) }) as JsonObject
    return parseAgentImpact(row, agent)
}

internal fun parseAgentImpact(row: JsonObject, agent: ManagementDirectory.Agent): AgentImpact {
    check(row.keys == setOf(
        "agent", "sole", "system", "talk", "roles", "wildcardRoles", "profiles", "pendingProfiles",
        "suspendedProfiles", "routes", "setup", "extensions", "inventory", "jobs", "sessions", "operations", "enrollments", "execution",
        "storage", "configuration",
    ))
    check(row.getValue("agent") == buildJsonObject {
        put("kind", "agent")
        put("id", agent.id)
        put("origin", agent.origin)
        agent.name?.let { put("name", it) }
        agent.model?.let { put("model", it) }
    })
    fun JsonObject.flag(key: String) = when (getValue(key)) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false
        else -> error("Invalid agent flag")
    }
    val configuration = when (val state = row.getValue("configuration")) {
        JsonNull -> null
        JsonPrimitive("entry_changed") -> AgentImpact.Configuration.EntryChanged
        JsonPrimitive("runtime_changed") -> AgentImpact.Configuration.RuntimeChanged
        is JsonObject -> {
            check(state.keys == setOf("nameMatches", "modelMatches"))
            val model = if (agent.origin == "external") {
                check(state.getValue("modelMatches") == JsonNull)
                null
            } else {
                state.flag("modelMatches")
            }
            AgentImpact.Configuration.Comparison(state.flag("nameMatches"), model)
        }
        else -> error("Invalid agent configuration comparison")
    }
    val inventory = row.getValue("inventory").takeUnless { it == JsonNull }?.let { it as JsonObject }?.run {
        check(keys == setOf("inventories", "grants", "diagnosticViewers"))
        AgentImpact.Inventory(count("inventories"), count("grants"), count("diagnosticViewers"))
    }
    val jobs = row.getValue("jobs").takeUnless { it == JsonNull }?.let { it as JsonObject }?.run {
        check(keys == setOf("total", "enabled"))
        AgentImpact.Jobs(count("total"), count("enabled")).also { check(it.enabled <= it.total) }
    }
    val storage = (row.getValue("storage") as JsonObject).run {
        check(keys == setOf("auth", "sessions"))
        fun blocked(name: String) = if (getValue(name) == JsonNull) null else flag(name)
        AgentImpact.Storage(blocked("auth"), blocked("sessions"))
    }
    val execution = row.getValue("execution").takeUnless { it == JsonNull }?.let { it as JsonObject }?.run {
        check(keys == setOf("policies", "allowlist", "mcpTools"))
        AgentImpact.Execution(count("policies"), count("allowlist"), count("mcpTools")).also {
            check(it.policies > 0 || (it.allowlist == 0 && it.mcpTools == 0))
        }
    }
    return AgentImpact(
        agent, row.flag("sole"), row.flag("system"), row.flag("talk"),
        row.count("roles"), row.count("wildcardRoles"), row.count("profiles"),
        row.count("pendingProfiles"), row.count("suspendedProfiles"), row.count("routes"),
        row.count("setup"), row.count("extensions"), inventory, jobs, if (row.getValue("sessions") == JsonNull) null else row.count("sessions"),
        row.count("operations"), row.count("enrollments"), storage, execution, configuration,
    ).also {
        check(it.pendingProfiles <= it.profiles && it.suspendedProfiles <= it.profiles)
    }
}

@Composable
internal fun AgentImpactFields(impact: AgentImpact) {
    val unknown = stringResource(R.string.profile_impact_unknown)
    Text(stringResource(R.string.agent_compare_heading), style = ElementTheme.typography.fontBodyMdMedium)
    when (val state = impact.configuration) {
        null -> Text(unknown)
        AgentImpact.Configuration.EntryChanged -> Text(stringResource(R.string.agent_compare_entry))
        AgentImpact.Configuration.RuntimeChanged -> Text(stringResource(R.string.agent_compare_runtime))
        is AgentImpact.Configuration.Comparison -> {
            val same = stringResource(R.string.agent_compare_same)
            val changed = stringResource(R.string.agent_compare_changed)
            ManagementField(R.string.agent_compare_name, if (state.nameMatches) same else changed)
            state.modelMatches?.let { ManagementField(R.string.agent_compare_model, if (it) same else changed) }
            if (!state.nameMatches || state.modelMatches == false) {
                Text(stringResource(R.string.gateway_status_review))
            }
        }
    }
    if (impact.storage.auth == true) Text(stringResource(R.string.agent_impact_auth_owner))
    if (impact.storage.sessions == true) Text(stringResource(R.string.agent_impact_session_owner))
    if (impact.storage.auth == null || impact.storage.sessions == null) {
        Text(stringResource(R.string.agent_impact_storage_unknown))
    }
    if (impact.sole) Text(stringResource(R.string.agent_impact_sole))
    if (impact.system) Text(stringResource(R.string.agent_impact_system))
    if (impact.talk) Text(stringResource(R.string.agent_impact_talk))
    Text(stringResource(R.string.agent_impact_access), style = ElementTheme.typography.fontBodyMdMedium)
    ManagementField(R.string.agent_impact_profiles, impact.profiles.toString())
    ManagementField(R.string.agent_impact_pending, impact.pendingProfiles.toString())
    ManagementField(R.string.agent_impact_suspended, impact.suspendedProfiles.toString())
    ManagementField(R.string.agent_impact_roles, impact.roles.toString())
    ManagementField(R.string.agent_impact_wildcard, impact.wildcardRoles.toString())
    ManagementField(R.string.agent_impact_routes, impact.routes.toString())
    ManagementField(R.string.agent_impact_enrollments, impact.enrollments.toString())
    Text(stringResource(R.string.profile_config_heading), style = ElementTheme.typography.fontBodyMdMedium)
    ManagementField(R.string.profile_config_inventories, impact.inventory?.inventories?.toString() ?: unknown)
    ManagementField(R.string.agent_impact_grants, impact.inventory?.grants?.toString() ?: unknown)
    ManagementField(R.string.profile_config_diagnostics, impact.inventory?.diagnosticViewers?.toString() ?: unknown)
    ManagementField(R.string.profile_config_setup, impact.setup.toString())
    ManagementField(R.string.agent_impact_extensions, impact.extensions.toString())
    Text(stringResource(R.string.agent_impact_execution), style = ElementTheme.typography.fontBodyMdMedium)
    ManagementField(R.string.agent_impact_policies, impact.execution?.policies?.toString() ?: unknown)
    ManagementField(R.string.agent_impact_allowlist, impact.execution?.allowlist?.toString() ?: unknown)
    ManagementField(R.string.agent_impact_mcp, impact.execution?.mcpTools?.toString() ?: unknown)
    Text(stringResource(R.string.agent_impact_work), style = ElementTheme.typography.fontBodyMdMedium)
    ManagementField(R.string.agent_impact_sessions, impact.sessions?.toString() ?: unknown)
    ManagementField(R.string.agent_impact_operations, impact.operations.toString())
    ManagementField(R.string.agent_impact_jobs, impact.jobs?.total?.toString() ?: unknown)
    ManagementField(R.string.profile_impact_enabled, impact.jobs?.enabled?.toString() ?: unknown)
    Text(stringResource(R.string.agent_impact_note))
}
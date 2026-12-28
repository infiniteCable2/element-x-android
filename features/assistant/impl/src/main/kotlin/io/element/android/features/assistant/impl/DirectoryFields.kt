/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme

@Composable
internal fun DirectoryFields(
    snapshot: ManagementDirectory,
    edit: ((ManagementDirectory.Person) -> Unit)? = null,
    chooseModel: ((ManagementDirectory.Agent) -> Unit)? = null,
    inspect: ((ManagementDirectory.Person) -> Unit)? = null,
    impact: ProfileImpact? = null,
    reviewAccess: ((ManagementDirectory.Person) -> Unit)? = null,
    reviewAgent: ((ManagementDirectory.Person) -> Unit)? = null,
    inspectAgent: ((ManagementDirectory.Agent) -> Unit)? = null,
    agentImpact: AgentImpact? = null,
    reviewLogins: ((ManagementDirectory.Person) -> Unit)? = null,
    reviewArchive: ((ManagementDirectory.Person) -> Unit)? = null,
    reviewRemoval: ((ManagementDirectory.Agent) -> Unit)? = null,
    renameAgent: ((ManagementDirectory.Agent) -> Unit)? = null,
    inspectChannels: ((ManagementDirectory.Person) -> Unit)? = null,
    reviewRole: ((ManagementDirectory.Person) -> Unit)? = null,
    reviewDevices: ((ManagementDirectory.Person) -> Unit)? = null,
    inviteMember: ((ManagementDirectory.Person) -> Unit)? = null,
    reviewInbox: ((ManagementDirectory.Person) -> Unit)? = null,
) {
    Text(stringResource(R.string.directory_hint))
    val (archived, current) = remember(snapshot) { snapshot.people.partition { it.archived } }
    var showArchive by remember(snapshot) { mutableStateOf(impact?.person?.archived == true) }
    Text(stringResource(R.string.directory_people, current.size), style = ElementTheme.typography.fontBodyMdMedium)
    if (archived.isNotEmpty()) {
        TextButton(onClick = { showArchive = !showArchive }) {
            Text(stringResource(if (showArchive) R.string.profile_archive_hide else R.string.profile_archive_show, archived.size))
        }
    }
    for (person in if (showArchive) current + archived else current) {
        HorizontalDivider()
        val expanded = impact?.person == person
        DirectoryEntry(expanded) {
            Text(person.name ?: stringResource(R.string.directory_unnamed), style = ElementTheme.typography.fontBodyMdMedium)
            Text(person.id)
            if (person.self) Text(stringResource(R.string.directory_self))
            if (person.owner) Text(stringResource(R.string.directory_owner))
            if (person.suspended) {
                Text(stringResource(if (person.archived) R.string.profile_archived else R.string.profile_suspended))
            }
            if (person.pending) {
                val enrollment = impact?.takeIf { expanded }?.enrollment
                val label = when {
                    enrollment == null -> R.string.directory_pending
                    enrollment.approvals > 0 -> R.string.screen_logins_approved
                    enrollment.applications > 0 -> R.string.profile_request_pending
                    enrollment.invitations > 0 -> R.string.screen_management_waiting
                    else -> R.string.directory_pending
                }
                Text(stringResource(label))
            } else if (edit != null && person.canRename()) {
                TextButton(onClick = { edit(person) }) { Text(stringResource(R.string.profile_rename)) }
            }
            if (inspect != null) {
                TextButton(onClick = { inspect(person) }) {
                    Text(stringResource(if (expanded) R.string.profile_impact_hide else R.string.profile_impact_show))
                }
                if (impact != null && expanded) {
                    if (reviewInbox != null && (impact.enrollment.invitations > 0 || impact.enrollment.applications > 0)) {
                        TextButton(onClick = { reviewInbox(person) }) { Text(stringResource(R.string.profile_inbox_review)) }
                    }
                    if (reviewLogins != null && !person.self && !person.owner && (impact.issued > 0 || impact.enrollment.approvals > 0)) {
                        TextButton(onClick = { reviewLogins(person) }) { Text(stringResource(R.string.profile_logins)) }
                    }
                    if (inspectChannels != null && impact.reservations > 0) {
                        TextButton(onClick = { inspectChannels(person) }) {
                            val label = if (impact.personalChannels == null) R.string.profile_channels_show else R.string.profile_channels_hide
                            Text(stringResource(label))
                        }
                    }
                    ProfileImpactFields(impact)
                    if (reviewArchive != null && person.canReviewSuspension() && person.suspended) {
                        if (person.archived || impact.readyForArchive()) {
                            TextButton(onClick = { reviewArchive(person) }) {
                                Text(stringResource(if (person.archived) R.string.profile_unarchive_review else R.string.profile_archive_review))
                            }
                        } else {
                            Text(stringResource(R.string.profile_archive_pending))
                        }
                    }
                    if (reviewAccess != null && !person.archived && person.canReviewSuspension()) {
                        TextButton(onClick = { reviewAccess(person) }) {
                            Text(stringResource(if (person.suspended) R.string.profile_review_resume else R.string.profile_review_suspend))
                        }
                    }
                }
            }
            if (expanded && person.canManageMember()) {
                if (reviewDevices != null) {
                    TextButton(onClick = { reviewDevices(person) }) { Text(stringResource(R.string.screen_member_devices)) }
                }
                if (reviewRole != null) {
                    TextButton(onClick = { reviewRole(person) }) { Text(stringResource(R.string.roles_view)) }
                }
                if (inviteMember != null) {
                    TextButton(onClick = { inviteMember(person) }) { Text(stringResource(R.string.screen_member_invite_selected)) }
                }
            }
            if (reviewAgent != null && person.canManageMember()) {
                TextButton(onClick = { reviewAgent(person) }) { Text(stringResource(R.string.assignment_start)) }
            }
            if (person.assigned != null && person.assigned != person.role) {
                ManagementField(R.string.directory_assigned, person.assigned)
            }
            val source = when (person.source) {
                "assigned" -> R.string.directory_direct
                "githubLogin" -> R.string.directory_github
                else -> R.string.directory_default
            }
            if (person.role != null) {
                ManagementField(source, person.role)
            } else if (!person.owner) {
                Text(stringResource(R.string.directory_no_role))
            }
            if (person.all) {
                Text(stringResource(R.string.directory_all))
            } else if (person.agents != null) {
                val agents = person.agents
                var showAll by remember(person) { mutableStateOf(false) }
                val visible = if (showAll) agents else agents.take(3)
                ManagementField(R.string.directory_access, visible.joinToString().ifEmpty { stringResource(R.string.directory_none) })
                if (agents.size > 3) {
                    TextButton(onClick = { showAll = !showAll }) {
                        Text(
                            if (showAll) stringResource(R.string.directory_collapse_agents)
                            else stringResource(R.string.directory_show_agents, agents.size)
                        )
                    }
                }
            }
        }
    }
    HorizontalDivider()
    Text(stringResource(R.string.directory_agents, snapshot.agents.size), style = ElementTheme.typography.fontBodyMdMedium)
    for (agent in snapshot.agents) {
        val expanded = agentImpact?.agent == agent
        DirectoryEntry(expanded) {
            Text(agent.name ?: agent.id, style = ElementTheme.typography.fontBodyMdMedium)
            if (agent.name != null && agent.name != agent.id) Text(agent.id)
            if (renameAgent != null && agent.origin != "external") {
                TextButton(onClick = { renameAgent(agent) }) { Text(stringResource(R.string.agent_name_edit)) }
            }
            if (inspectAgent != null) {
                TextButton(onClick = { inspectAgent(agent) }) {
                    Text(stringResource(if (expanded) R.string.profile_impact_hide else R.string.agent_impact_show))
                }
                if (agentImpact != null && expanded) {
                    AgentImpactFields(agentImpact)
                    if (reviewRemoval != null && agent.origin != "external") {
                        TextButton(onClick = { reviewRemoval(agent) }) { Text(stringResource(R.string.screen_retire_preview)) }
                    }
                }
            }
            if (agent.origin == "external") {
                Text(stringResource(R.string.directory_external))
            } else {
                val label = if (agent.origin == "agent") R.string.directory_custom else R.string.directory_inherited
                ManagementField(label, agent.model ?: stringResource(R.string.directory_no_model))
                if (chooseModel != null && (agent.origin == "default" || agent.model != null)) {
                    TextButton(onClick = { chooseModel(agent) }) { Text(stringResource(R.string.agent_model_edit)) }
                }
            }
        }
        HorizontalDivider()
    }
}

// Confirmation temporarily replaces the directory. Reveal the result by its content
// after it returns, even when expanding an earlier entry changed the scroll range.
@Composable
private fun DirectoryEntry(expanded: Boolean, content: @Composable () -> Unit) {
    if (!expanded) {
        content()
        return
    }
    val requester = remember { BringIntoViewRequester() }
    Column(Modifier.bringIntoViewRequester(requester), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        content()
    }
    LaunchedEffect(requester) { requester.bringIntoView() }
}

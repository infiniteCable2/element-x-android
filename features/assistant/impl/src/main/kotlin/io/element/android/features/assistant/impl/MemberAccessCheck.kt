/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorSession

// Keep only the two assignments being compared, never a review ID or a session.
internal class MemberAccessCheck private constructor(
    session: AssistantOperatorSession,
    private val profile: String,
    private val previous: Assignment,
    private val requested: Assignment,
) : ManagementCheck(
    session,
    if (previous.agent != requested.agent) MANAGEMENT_DIRECTORY else MemberInvitation.OPTIONS,
    R.string.member_access_recheck,
    R.string.member_access_unavailable,
) {
    // Directory entries identify role and agent. Role options also include the scope ceiling.
    private data class Assignment(val role: String, val agent: String, val scopes: Set<String>? = null)

    companion object {
        private fun MemberRole.assignment() = Assignment(name, agent, scopes.toSet())

        fun role(session: AssistantOperatorSession, current: MemberRole, selected: MemberRole): MemberAccessCheck {
            check(current.agent == selected.agent && current.name != selected.name)
            return MemberAccessCheck(session, checkNotNull(current.existing).profile, current.assignment(), selected.assignment())
        }

        fun agent(session: AssistantOperatorSession, current: ManagementDirectory.Person, selected: MemberRole): MemberAccessCheck {
            check(current.canManageMember())
            val before = Assignment(checkNotNull(current.role), checkNotNull(current.agents).single())
            check(before.agent != selected.agent && before.role != selected.name)
            return MemberAccessCheck(session, current.id, before, Assignment(selected.name, selected.agent))
        }
    }

    private val changingAgent = previous.agent != requested.agent

    override suspend fun compare(session: AssistantOperatorSession): Int {
        val current = if (changingAgent) {
            readManagementDirectory(session).people.singleOrNull { it.id == profile }?.takeIf { it.canManageMember() }?.let {
                Assignment(checkNotNull(it.role), checkNotNull(it.agents).single())
            }
        } else {
            session.memberOptions(existing = true).singleOrNull { it.existing?.profile == profile }?.assignment()
        }
        return when (current) {
            null -> R.string.screen_member_changed
            previous -> R.string.member_access_previous
            requested -> if (changingAgent) R.string.member_access_agent else R.string.member_access_role
            else -> R.string.member_access_other
        }
    }
}

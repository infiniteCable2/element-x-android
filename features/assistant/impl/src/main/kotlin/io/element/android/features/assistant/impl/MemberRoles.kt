/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val MANAGEMENT_ROLE = "users.management.role"

internal fun deviceActions(actions: Set<String>): Set<String> =
    setOf(MANAGEMENT_SITES, MANAGEMENT_OFFERS, MANAGEMENT_NODES).intersect(actions)

internal class MemberDeviceMenu(val person: MemberRole, val methods: Set<String>) {
    val select = CompletableDeferred<String?>()
}

// Reopen only this directory entry in the new session. Never substitute a namesake or an unfiltered list.
internal suspend fun AssistantOperatorSession.memberDeviceMenu(target: ManagementDirectory.Person, offered: Set<String>): MemberDeviceMenu? {
    check(MANAGEMENT_DIRECTORY in methods && MANAGEMENT_IMPACT in methods)
    val available = deviceActions(peopleActions(methods)).intersect(offered)
    check(available.isNotEmpty())
    val person = memberOptions(existing = true, target = target).singleOrNull() ?: return null
    return MemberDeviceMenu(person, available)
}

internal class MemberSelection(val people: List<MemberRole>, val method: String = MANAGEMENT_ROLE) {
    val select = CompletableDeferred<MemberRole?>()
}

internal class RoleSelection(val current: MemberRole, val choices: List<MemberRole>, val newReader: MemberRole? = null) {
    val select = CompletableDeferred<MemberRole?>()
}

// A readback is scoped to the current screen and carries no review or write token.
internal abstract class MemberReadback(
    person: MemberRole,
    session: AssistantOperatorSession,
    val method: String,
    val label: Int,
    val unavailable: Int,
) {
    private val operator = checkNotNull(session.operatorId)
    private val account = checkNotNull(session.channelAccountId)
    private val profile = checkNotNull(person.existing).profile
    private val role = person.copy(existing = null)

    protected suspend fun resolve(session: AssistantOperatorSession): MemberRole? {
        check(operator == session.operatorId && account == session.channelAccountId)
        val people = MemberRoles(session).load(method).people
        val current = people.singleOrNull { it.existing?.profile == profile } ?: return null
        return current.takeIf { it.copy(existing = null) == role }
    }

    abstract suspend fun read(session: AssistantOperatorSession): Int
}

internal class MemberRoles(private val session: AssistantOperatorSession) {
    private var people = emptyList<MemberRole>()
    private var review: RoleSelection? = null

    suspend fun load(method: String = MANAGEMENT_ROLE, target: ManagementDirectory.Person? = null): MemberSelection {
        review = null
        people = emptyList()
        check(method == MANAGEMENT_ROLE || method == MANAGEMENT_OFFERS || method == MANAGEMENT_SITES || method == MANAGEMENT_NODES)
        check(method in session.methods)
        people = session.memberOptions(existing = true, target = target)
        return MemberSelection(people, method)
    }

    suspend fun options(person: MemberRole): RoleSelection {
        review = null
        check(MANAGEMENT_ROLE in session.methods && people.any { it === person })
        val member = checkNotNull(person.existing)
        var reader: MemberRole? = null
        val choices = readMemberRoles(existing = false) { after ->
            val page = session.request(MANAGEMENT_ROLE, buildJsonObject {
                put("operation", "options")
                put("reviewId", member.reviewId)
                after?.let { put("after", it) }
            }) as JsonObject
            if ("newReadRole" in page) {
                check(after == null && person.scopes.toSet() == setOf("operator.read", MatrixOperatorConnection.PERSONAL_PAIRING))
                val name = page.identifier("newReadRole")
                check(name != person.name && Regex("read-[a-f0-9]{32}").matches(name))
                reader = MemberRole(name, person.agent, listOf("operator.read"))
            }
            JsonObject(page - "newReadRole")
        }
        check(reader == null || choices.none { it.name == reader?.name || it.scopes == listOf("operator.read") })
        check(choices.all { it.agent == person.agent && it.name != person.name })
        return RoleSelection(person, choices, reader).also { review = it }
    }

    suspend fun apply(selected: MemberRole) {
        val offer = checkNotNull(review)
        val creating = selected === offer.newReader
        check(creating || offer.choices.any { it === selected })
        review = null
        people = emptyList()
        val id = checkNotNull(offer.current.existing).reviewId
        val response = session.request(MANAGEMENT_ROLE, buildJsonObject {
            put("operation", if (creating) "createReadRole" else "apply")
            put("reviewId", id)
            put("role", selected.name)
        })
        check(response == buildJsonObject {
            if (creating) put("outcome", "saved")
            put("reviewId", id)
            put("role", selected.name)
        })
    }
}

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
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal data class ExistingMember(val profile: String, val displayName: String, val reviewId: String)

internal data class MemberRole(val name: String, val agent: String, val scopes: List<String>, val existing: ExistingMember? = null) {
    val cursor: String get() = existing?.profile ?: name
}

internal data class MemberDraft(val name: String, val sender: String, val role: MemberRole) {
    fun valid() = validName(name) && validSender(sender)

    companion object {
        fun validSender(sender: String) = sender.matches(Regex("@[!-9;-~]{1,255}:[!-~]{1,255}"))

        fun validName(name: String) = name.length in 1..256 && name.isNotBlank() && name == name.trim() &&
            name.none { it.isISOControl() || it.category == CharCategory.FORMAT }
    }
}

internal fun ManagementDirectory.Person.canManageMember() =
    !self && !owner && !pending && !suspended && !archived && source == "assigned" && role != null && role == assigned &&
        !all && more == 0 && agents?.size == 1 && !name.isNullOrBlank() && canSuspend

/** A directory shortcut must resolve exactly the member shown, even if names are duplicated. */
internal suspend fun AssistantOperatorSession.memberOptions(
    existing: Boolean,
    target: ManagementDirectory.Person? = null,
): List<MemberRole> {
    check(MemberInvitation.OPTIONS in methods)
    if (target != null) check(existing && target.canManageMember())
    val choices = readMemberRoles(existing) { after ->
        val reply = request(MemberInvitation.OPTIONS, buildJsonObject {
            if (existing) put("existing", true)
            after?.let { put("after", it) }
            if (target != null) {
                put("profileId", target.id)
                put("updatedAt", target.updatedAt)
            }
        }) as JsonObject
        check(target == null || "next" !in reply)
        reply
    }
    if (target != null && choices.isNotEmpty()) {
        val choice = choices.single()
        val person = checkNotNull(choice.existing)
        check(person.profile == target.id && person.displayName == target.name)
        check(choice.name == target.role && choice.agent == target.agents?.single())
    }
    return choices
}

/** An offer belongs to this single confirmed connection. Never retry a write on transport loss. */
internal class MemberInvitation(private val session: AssistantOperatorSession) {
    val account = requireNotNull(session.channelAccountId).also { require(it.isNotBlank()) }
    private var offered = emptyList<MemberRole>()
    private var submitted = false
    private val setup = if (PERSONAL_AGENT in session.methods) PersonalAgentSetup(session) else null
    var lastSetup: AgentReceipt? = null
        private set

    class SetupChanged : IllegalStateException()

    suspend fun options(existing: Boolean = false, target: ManagementDirectory.Person? = null): List<MemberRole> {
        check(!submitted && INVITE in session.methods)
        offered = emptyList()
        lastSetup = null
        val choices = session.memberOptions(existing, target)
        // The gateway's last receipt belongs to this operator. It is not a list of eligible roles.
        if (choices.any { personalAgentIdPattern.matches(it.agent) }) {
            lastSetup = setup?.status()?.takeIf { receipt -> choices.any { it.agent == receipt.proposal.id } }
        }
        offered = choices.toList()
        return offered
    }

    suspend fun issue(draft: MemberDraft, beforeWrite: () -> Unit = {}): EnrollmentRow {
        val role = draft.role
        require(!submitted && draft.valid() && offered.any { it === role })
        check(account == session.channelAccountId && INVITE in session.methods)
        val existing = role.existing
        require(existing == null || existing.displayName == draft.name)
        submitted = true
        if (setup != null && personalAgentIdPattern.matches(role.agent)) {
            val reviewed = lastSetup?.takeIf { it.proposal.id == role.agent }
            val current = setup.status()?.takeIf { it.proposal.id == role.agent }
            if (reviewed != current) throw SetupChanged()
            check(account == session.channelAccountId && INVITE in session.methods)
        }
        beforeWrite()
        val response = session.request(INVITE, buildJsonObject {
            putJsonObject("identity") {
                put("channelId", "matrix")
                put("accountId", account)
                put("senderId", draft.sender)
            }
            if (existing == null) {
                putJsonObject("newProfile") {
                    put("displayName", draft.name)
                    put("role", role.name)
                    put("agentId", role.agent)
                }
            } else {
                putJsonObject("existingProfile") {
                    put("profileId", existing.profile)
                    put("reviewId", existing.reviewId)
                }
            }
            put("scopes", JsonArray(role.scopes.map(::JsonPrimitive)))
        }) as JsonObject
        check(response.keys == setOf("id", "profileId", "expiresAtMs"))
        check(existing == null || response.identifier("profileId") == existing.profile)
        val expiry = response.getValue("expiresAtMs") as JsonPrimitive
        check(!expiry.isString)
        return EnrollmentRow(
            id = response.identifier("id"),
            profile = response.identifier("profileId"),
            role = role.name,
            account = account,
            sender = draft.sender,
            expiresAt = checkNotNull(expiry.longOrNull).also { check(it > 0) },
            scopes = role.scopes,
            applicant = null,
            assignment = EnrollmentRow.Assignment(draft.name, role.agent),
        )
    }

    companion object {
        const val OPTIONS = "users.enrollment.options"
        const val INVITE = "users.enrollment.invite"
    }
}

internal suspend fun readMemberRoles(existing: Boolean, fetch: suspend (String?) -> JsonObject): List<MemberRole> {
    val roles = mutableListOf<MemberRole>()
    var after: String? = null
    do {
        val page = fetch(after)
        check(page.keys.all { it == "entries" || it == "next" })
        val entries = page.getValue("entries") as JsonArray
        check(entries.size <= (if (existing) 2 else 8) && (entries.isNotEmpty() || (after == null && "next" !in page)))
        for (value in entries) {
            val row = value as JsonObject
            val fields = setOf("role", "agentId", "scopes")
            val member = if (existing) {
                check(row.keys == fields + setOf("profileId", "displayName", "reviewId"))
                val display = row.getValue("displayName") as JsonPrimitive
                check(display.isString && MemberDraft.validName(display.content))
                val review = row.identifier("reviewId")
                check(ENROLLMENT_REVIEW_ID.matches(review) && roles.none { it.existing?.reviewId == review })
                ExistingMember(row.identifier("profileId"), display.content, review)
            } else {
                check(row.keys == fields)
                null
            }
            val choice = MemberRole(row.identifier("role"), row.identifier("agentId"), row.personalScopes("scopes"), member)
            check(roles.none { it.cursor == choice.cursor } && roles.size < 256)
            roles.add(choice)
        }
        after = if ("next" in page) page.identifier("next").also { check(it == roles.last().cursor) } else null
    } while (after != null)
    return roles
}

internal fun JsonObject.identifier(key: String): String {
    val raw = getValue(key) as JsonPrimitive
    require(raw.isString && raw.content.length in 1..128)
    require(raw.content.none { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT })
    return raw.content
}

internal val ENROLLMENT_REVIEW_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

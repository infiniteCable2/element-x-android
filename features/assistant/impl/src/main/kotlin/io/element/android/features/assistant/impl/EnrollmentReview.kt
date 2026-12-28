/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal data class EnrollmentRow(
    val id: String,
    val profile: String,
    val role: String?,
    val account: String,
    val sender: String,
    val expiresAt: Long,
    val scopes: List<String>,
    val applicant: Applicant?,
    val assignment: Assignment? = null,
    val room: RoomOffer? = null,
    val discardReviewId: String? = null,
    val verification: Verification? = null,
    val roomChoices: List<RoomOffer> = emptyList(),
) {
    fun invitation() = copy(applicant = null, room = null, discardReviewId = null, verification = null, roomChoices = emptyList())

    data class Verification(val device: String, val status: Status)
    enum class Status { Pending, Complete, Failed }
    data class RoomOffer(val reviewId: String, val conversation: String, val comparison: Comparison? = null)
    class Comparison(val device: String, val numbers: List<String>, val symbols: List<String>)
    data class Assignment(val displayName: String, val agent: String)
    data class Applicant(val request: String, val device: String, val operator: String)
}

internal enum class EnrollmentResult { Approved, Rejected, Withdrawn, Discarded, Joined, Pending, Verified, Failed, Mismatch }

internal sealed interface EnrollmentDecision {
    data object Join : EnrollmentDecision
    data class ChooseRoom(val offer: EnrollmentRow.RoomOffer) : EnrollmentDecision
    data class Compare(val matches: Boolean) : EnrollmentDecision
    data object Revoke : EnrollmentDecision
    data object Discard : EnrollmentDecision
    data object Reject : EnrollmentDecision
    data class Approve(val scopes: Set<String>) : EnrollmentDecision
}

/** One reviewed page per physical connection. No automatic replay after a lost response. */
internal class EnrollmentReview(private val session: AssistantOperatorSession) {
    // Null means the read is incomplete or invalidated. An empty list is a valid review.
    private var reviewed: List<EnrollmentRow>? = null

    suspend fun load(person: ManagementDirectory.Person? = null, invitation: EnrollmentRow? = null): List<EnrollmentRow> {
        reviewed = null
        if (invitation != null) {
            require(person == null && invitation.account == session.channelAccountId && ID.matches(invitation.id))
        }
        val rows = mutableListOf<EnrollmentRow>()
        var after: String? = null
        do {
            val page = request(LIST, buildJsonObject {
                after?.let { put("after", it) }
                invitation?.let { put("invitationId", it.id) }
                if (person != null) {
                    put("profileId", person.id)
                    put("updatedAt", person.updatedAt)
                }
            })
            val entries = page.getValue("entries") as JsonArray
            if (entries.isEmpty()) {
                check(after == null && "next" !in page)
                break
            }
            val row = parse(entries.single() as JsonObject)
            check(person == null || row.profile == person.id)
            if (invitation != null) {
                // A reissued invitation for the same person requires its own review.
                check("next" !in page && invitation.account == session.channelAccountId)
                check(row.invitation() == invitation)
            }
            check(rows.none { it.id == row.id || (row.applicant != null && it.applicant?.request == row.applicant.request) })
            rows.add(row)
            after = if ("next" in page) page.id("next").also { check(it == row.id && rows.size < 64) } else null
        } while (after != null)
        return rows.toList().also { reviewed = it }
    }

    fun canFollow(row: EnrollmentRow): Boolean =
        reviewed.orEmpty().any { it === row } && row.account == session.channelAccountId && row.assignment != null &&
            row.applicant == null && row.room == null && row.roomChoices.isEmpty() && row.verification?.status != EnrollmentRow.Status.Failed

    /** Refresh a single invitation only while no decision is on screen. Every list call replaces the previous review IDs. */
    suspend fun follow(row: EnrollmentRow, stop: Deferred<Unit>): List<EnrollmentRow> {
        require(canFollow(row))
        val original = row.invitation()
        repeat(12) { index ->
            if (index > 0 && withTimeoutOrNull(5_000) { stop.await() } != null) return checkNotNull(reviewed)
            val next = load(invitation = original).singleOrNull() ?: return emptyList()
            if (stop.isCompleted || !canFollow(next) || next.verification != row.verification) return checkNotNull(reviewed)
        }
        return checkNotNull(reviewed)
    }

    /** A decision racing a changed or failed read must never reach the gateway. */
    suspend fun <T : Any> awaitCurrent(choice: Deferred<T>): T? {
        checkNotNull(reviewed)
        var accepted = false
        try {
            while (true) {
                val picked = withTimeoutOrNull(30_000L) { choice.await() }
                if (picked != null) {
                    accepted = true
                    return picked
                }
                val reply = request(LIST, buildJsonObject { put("checkOnly", true) })
                if (reply == buildJsonObject { put("current", false) }) return null
                check(reply == buildJsonObject { put("current", true) })
            }
        } finally {
            if (!accepted) reviewed = null
        }
    }

    fun canResolve(row: EnrollmentRow) =
        reviewed.orEmpty().any { it === row } && (if (row.applicant == null) REVOKE else DECIDE) in session.methods

    suspend fun decide(row: EnrollmentRow, action: EnrollmentDecision): EnrollmentResult {
        check(reviewed.orEmpty().any { it === row })
        reviewed = null
        if (action == EnrollmentDecision.Join || action is EnrollmentDecision.ChooseRoom || action is EnrollmentDecision.Compare) {
            val offer = if (action is EnrollmentDecision.ChooseRoom) {
                require(row.room == null && row.roomChoices.any { it === action.offer })
                action.offer
            } else {
                requireNotNull(row.room)
            }
            require(row.applicant == null && row.assignment != null)
            val comparison = action as? EnrollmentDecision.Compare
            require((offer.comparison != null) == (comparison != null))
            val receipt = request(if (comparison == null) JOIN else VERIFY, buildJsonObject {
                comparison?.let { put("matches", it.matches) }
                put("id", row.id)
                put("reviewId", offer.reviewId)
            })
            check(receipt.id("id") == row.id && receipt.id("reviewId") == offer.reviewId && receipt["submitted"] == JsonPrimitive(true))
            if (comparison?.matches != true) {
                check("verification" !in receipt)
                return if (comparison == null) EnrollmentResult.Joined else EnrollmentResult.Mismatch
            }
            return when (receipt["verification"]) {
                JsonPrimitive("complete") -> EnrollmentResult.Verified
                JsonPrimitive("failed") -> EnrollmentResult.Failed
                null -> EnrollmentResult.Pending
                else -> error("Invalid verification result")
            }
        }
        if (action == EnrollmentDecision.Discard) {
            require(row.applicant == null && row.assignment != null)
            val reviewId = requireNotNull(row.discardReviewId)
            val receipt = request(REVOKE, buildJsonObject {
                put("id", row.id)
                put("discard", buildJsonObject {
                    put("profileId", row.profile)
                    put("reviewId", reviewId)
                })
            })
            check(receipt == buildJsonObject {
                put("revoked", true)
                put("discardedProfileId", row.profile)
                put("reviewId", reviewId)
            })
            return EnrollmentResult.Discarded
        }
        if (action == EnrollmentDecision.Revoke) {
            require(row.applicant == null)
            val receipt = request(REVOKE, buildJsonObject { put("id", row.id) })
            check(receipt == buildJsonObject { put("revoked", true) })
            return EnrollmentResult.Withdrawn
        }
        val requestId = requireNotNull(row.applicant).request
        val grant = (action as? EnrollmentDecision.Approve)?.scopes?.sorted()
        if (grant != null) require("operator.read" in grant && row.scopes.containsAll(grant))
        val receipt = request(DECIDE, buildJsonObject {
            put("requestId", requestId)
            put("approve", grant != null)
            if (grant != null) put("approvedScopes", JsonArray(grant.map(::JsonPrimitive)))
        })
        check(receipt.id("requestId") == requestId)
        if (grant == null) {
            check(receipt.field("status") == "rejected" && "approvedScopes" !in receipt)
            return EnrollmentResult.Rejected
        }
        check(receipt.field("status") == "approved" && receipt.personalScopes("approvedScopes") == grant)
        return EnrollmentResult.Approved
    }

    private suspend fun request(method: String, params: JsonObject): JsonObject {
        check(method in session.methods)
        return session.request(method, params) as JsonObject
    }

    private fun parse(row: JsonObject): EnrollmentRow {
        val identity = row.getValue("identity") as JsonObject
        check(identity.field("channelId") == "matrix")
        val request = if ("requestId" in row) {
            val operator = row.field("operatorId")
            require(operator.matches(Regex("[0-9a-f]{64}")))
            EnrollmentRow.Applicant(row.id("requestId"), row.field("peerDeviceId"), operator)
        } else {
            check("peerDeviceId" !in row && "operatorId" !in row)
            null
        }
        val expires = row.getValue("expiresAtMs") as JsonPrimitive
        check(!expires.isString)
        return EnrollmentRow(
            id = row.id("id"),
            profile = row.field("profileId"),
            role = if (row.getValue("role") == JsonNull) null else row.field("role"),
            account = identity.field("accountId"),
            sender = identity.field("senderId"),
            expiresAt = checkNotNull(expires.longOrNull).also { check(it > 0) },
            scopes = row.personalScopes("scopes"),
            applicant = request,
            discardReviewId = if ("discardReviewId" in row) {
                check(request == null && row["assignment"] is JsonObject)
                row.id("profileId")
                row.id("discardReviewId")
            } else null,
            verification = row["verification"]?.let {
                check(request == null && "room" !in row && "assignment" in row)
                val data = it as JsonObject
                check(data.keys == setOf("peerDeviceId", "status"))
                val status = when (data.field("status")) {
                    "pending" -> EnrollmentRow.Status.Pending
                    "complete" -> EnrollmentRow.Status.Complete
                    "failed" -> EnrollmentRow.Status.Failed
                    else -> error("Invalid comparison status")
                }
                EnrollmentRow.Verification(verificationDevice(data), status)
            },
            roomChoices = row["roomChoices"]?.let { choices ->
                check(request == null && "assignment" in row && "room" !in row && "verification" !in row)
                require(choices is JsonArray && choices.size in 2..6)
                val offers = choices.map { choice ->
                    require(choice is JsonObject && choice.keys == setOf("reviewId", "conversationId"))
                    EnrollmentRow.RoomOffer(choice.id("reviewId"), choice.roomId())
                }
                check(offers.distinctBy { it.reviewId }.size == offers.size && offers.distinctBy { it.conversation }.size == offers.size)
                offers.takeIf { JOIN in session.methods }
            }.orEmpty(),
            room = row["room"]?.let {
                check(request == null && "assignment" in row)
                val offer = it as JsonObject
                val conversation = offer.roomId()
                val comparison = offer["comparison"]?.let { data ->
                    if (VERIFY in session.methods) parseComparison(data as JsonObject) else null
                }
                val method = if ("comparison" in offer) VERIFY else JOIN
                if (method in session.methods) EnrollmentRow.RoomOffer(offer.id("reviewId"), conversation, comparison) else null
            },
            assignment = row["assignment"]?.let {
                val value = it as JsonObject
                val name = value.getValue("displayName") as JsonPrimitive
                check(name.isString && MemberDraft.validName(name.content) && row.getValue("role") != JsonNull)
                EnrollmentRow.Assignment(name.content, value.field("agentId"))
            },
        )
    }

    private fun verificationDevice(data: JsonObject): String = data.field("peerDeviceId").also { device ->
        require(device.length in 1..128 && device.all { it.code in 33..126 })
    }

    private fun parseComparison(data: JsonObject): EnrollmentRow.Comparison {
        require(data.keys.all { it in setOf("peerDeviceId", "numbers", "symbols") })
        val device = verificationDevice(data)
        val numbers = data["numbers"]?.let { values ->
            (values as JsonArray).also { require(it.size == 3) }.map {
                val n = it as JsonPrimitive
                require(!n.isString && n.content.matches(Regex("[1-9][0-9]{3}")) && n.content.toInt() <= 9191)
                n.content
            }
        }.orEmpty()
        val symbols = data["symbols"]?.let { values ->
            (values as JsonArray).also { require(it.size == 7) }.map {
                val item = it as JsonPrimitive
                val symbol = item.content.removeSuffix("\uFE0F")
                require(item.isString && symbol.codePointCount(0, symbol.length) == 1)
                val code = symbol.codePointAt(0)
                require(code in 0x1F300..0x1FAFF || code in 0x2600..0x27BF || code in 0x2300..0x23FF || code in 0x2B00..0x2BFF)
                item.content
            }
        }.orEmpty()
        require(numbers.isNotEmpty() || symbols.isNotEmpty())
        return EnrollmentRow.Comparison(device, numbers, symbols)
    }

    private fun JsonObject.field(key: String): String {
        val raw = getValue(key) as JsonPrimitive
        require(raw.isString && raw.content.length in 1..512)
        require(raw.content.none { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT })
        return raw.content
    }

    private fun JsonObject.roomId() = field("conversationId").also { check(it.startsWith("!") && it.length in 2..255) }

    private fun JsonObject.id(key: String) = field(key).also { require(ID.matches(it)) }

    private companion object {
        const val VERIFY = "users.enrollment.verify"
        const val JOIN = "users.enrollment.join"
        const val LIST = "users.enrollment.list"
        const val DECIDE = "users.enrollment.decide"
        const val REVOKE = "users.enrollment.revoke"
        val ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

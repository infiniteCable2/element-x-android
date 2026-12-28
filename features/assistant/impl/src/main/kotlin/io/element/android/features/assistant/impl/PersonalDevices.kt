/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val PERSONAL_DEVICES = "users.enrollment.devices"

internal class EnrolledOperator(
    val review: String,
    val profile: String,
    val name: String,
    val operator: String,
    val role: String,
    val agent: String,
    val scopes: List<String>,
    val activated: Boolean,
    val assignmentChanged: Boolean = false,
    val confirmChatRole: String? = null,
    val confirmAgentId: String? = null,
    val firstLoginPending: Boolean = false,
    val pairingRequestedUntil: Long? = null,
    val limitedScopes: List<String>? = null,
    val suspended: Boolean = false,
)

internal enum class DeviceAction(val operation: String, val receipt: String, val approve: Boolean? = null) {
    Revoke("revoke", "revoked"),
    ConfirmChat("confirmChat", "confirmed"),
    ConfirmAgent("confirmAgent", "confirmed"),
    AllowPairing("decidePairing", "approved", true),
    DenyPairing("decidePairing", "approved", false),
}

internal class DeviceDecision(val row: EnrolledOperator, val action: DeviceAction)

internal class RevocationCheck(decision: DeviceDecision, session: AssistantOperatorSession) {
    private val operator = checkNotNull(session.operatorId?.takeIf { it.isNotBlank() })
    private val account = checkNotNull(session.channelAccountId?.takeIf { it.isNotBlank() })
    private val profile = decision.row.profile
    private val device = decision.row.operator

    init {
        require(decision.action == DeviceAction.Revoke && decision.row.activated)
    }

    suspend fun confirmed(session: AssistantOperatorSession): Boolean {
        check(operator == session.operatorId && account == session.channelAccountId && PERSONAL_DEVICES in session.methods)
        val reply = session.request(PERSONAL_DEVICES, buildJsonObject {
            put("operation", "checkRevocation")
            put("profileId", profile)
            put("operatorId", device)
        })
        return reply == buildJsonObject { put("revoked", true) }
    }
}

internal class VerifiedMatrixDevice(val user: String, val device: String)
internal class DeviceComparison(val row: EnrolledOperator, val match: VerifiedMatrixDevice? = null, val checking: Boolean = false)

internal class DeviceReview(
    rows: List<EnrolledOperator>,
    val requestsOnly: Boolean = false,
    val scoped: Boolean = false,
) {
    val rows = if (requestsOnly) rows.filter { it.pairingRequestedUntil != null } else rows
    val choice = CompletableDeferred<DeviceDecision?>()
    private val checks = Channel<EnrolledOperator>(capacity = 1)
    var comparison by mutableStateOf<DeviceComparison?>(null)
        private set

    fun compare(row: EnrolledOperator) {
        if (requestsOnly || !row.activated || row !in rows || choice.isCompleted || comparison?.checking == true) return
        comparison = DeviceComparison(row, checking = true)
        check(checks.trySend(row).isSuccess)
    }

    // Only the active, authenticated session reads the queue. A comparison never commits a choice.
    suspend fun awaitDecision(identify: suspend (EnrolledOperator) -> VerifiedMatrixDevice?): DeviceDecision? {
        while (true) {
            val row = select<EnrolledOperator?> {
                choice.onAwait { null }
                checks.onReceive { it }
            } ?: return choice.await()
            val match = identify(row)
            if (!choice.isCompleted) comparison = DeviceComparison(row, match)
        }
    }
}

/** Review handles are local to one confirmed operator connection. Never send a caller-selected key. */
internal class PersonalDevices(
    private val session: AssistantOperatorSession,
    private val person: ManagementDirectory.Person? = null,
) {
    private var reviewed = emptyList<EnrolledOperator>()

    suspend fun load(): List<EnrolledOperator> {
        reviewed = emptyList()
        if (person != null) check(!person.self && !person.owner)
        val rows = mutableListOf<EnrolledOperator>()
        var after: String? = null
        do {
            val result = call(buildJsonObject {
                put("operation", "list")
                person?.let { put("subject", it.impactSubject()) }
                after?.let { put("after", it) }
            })
            check(result.keys.all { it == "entries" || it == "next" })
            val entries = result.getValue("entries") as JsonArray
            check(entries.size <= 3 && (entries.isNotEmpty() || (after == null && "next" !in result)))
            for (item in entries) {
                val row = parse(item as JsonObject)
                if (person != null) {
                    check(row.profile == person.id && row.name == person.name && row.suspended == person.suspended)
                    check(row.pairingRequestedUntil == null && row.confirmChatRole == null && row.confirmAgentId == null)
                }
                check(rows.none { it.review == row.review || it.operator == row.operator })
                rows.add(row)
            }
            after = if ("next" in result) result.identifier("next").also { check(it == rows.last().review) } else null
        } while (after != null)
        reviewed = rows.toList()
        return reviewed
    }

    suspend fun identify(row: EnrolledOperator): VerifiedMatrixDevice? {
        check(row.activated && reviewed.any { it === row })
        val result = call(buildJsonObject {
            put("operation", "identify")
            put("reviewId", row.review)
        })
        check(result.identifier("reviewId") == row.review && reviewed.any { it === row })
        if (result.size == 1) return null
        check(result.keys == setOf("reviewId", "peer"))
        val peer = result.getValue("peer") as JsonObject
        check(peer.keys == setOf("channelId", "senderId", "peerDeviceId"))
        if (peer.identifier("channelId") != "matrix") return null
        val user = peer.getValue("senderId") as JsonPrimitive
        check(user.isString && MemberDraft.validSender(user.content))
        val device = peer.identifier("peerDeviceId")
        check(matrixDeviceId.matches(device))
        return VerifiedMatrixDevice(user.content, device)
    }

    suspend fun decide(decision: DeviceDecision) {
        val row = decision.row
        check((person == null && !row.suspended) || decision.action == DeviceAction.Revoke)
        check(reviewed.any { it === row })
        check(decision.action != DeviceAction.ConfirmChat || (row.confirmChatRole != null && row.confirmAgentId == null))
        check(decision.action != DeviceAction.ConfirmAgent || row.confirmAgentId != null)
        check(decision.action.approve == null || row.pairingRequestedUntil != null)
        reviewed = emptyList()
        val reply = call(buildJsonObject {
            put("operation", decision.action.operation)
            if (decision.action == DeviceAction.ConfirmAgent) {
                put("fromAgentId", row.agent)
                put("agentId", checkNotNull(row.confirmAgentId))
            }
            if (decision.action in setOf(DeviceAction.ConfirmChat, DeviceAction.ConfirmAgent) && row.limitedScopes != null) {
                put("limited", true)
            }
            decision.action.approve?.let { put("approve", it) }
            put("reviewId", row.review)
        })
        check(reply == buildJsonObject {
            put(decision.action.receipt, decision.action.approve ?: true)
            put("reviewId", row.review)
        })
    }

    private suspend fun call(input: JsonObject): JsonObject {
        check(PERSONAL_DEVICES in session.methods)
        return session.request(PERSONAL_DEVICES, input) as JsonObject
    }

    private fun parse(row: JsonObject): EnrolledOperator {
        val fields = setOf("reviewId", "profileId", "displayName", "operatorId", "role", "agentId", "scopes", "state")
        val optional = setOf(
            "suspended", "assignmentChanged", "confirmChatRole", "confirmAgentId", "firstLoginPending", "pairingRequestedUntil", "limitedScopes",
        )
        check(row.keys - optional == fields)
        val suspended = "suspended" in row
        if (suspended) {
            check(row["suspended"] == JsonPrimitive(true))
            check("confirmChatRole" !in row && "confirmAgentId" !in row && "pairingRequestedUntil" !in row && "limitedScopes" !in row)
        }
        val display = row.getValue("displayName") as JsonPrimitive
        check(display.isString && MemberDraft.validName(display.content))
        val activated = when (row.identifier("state")) {
            "approved" -> false
            "activated" -> true
            else -> error("Unknown personal device status")
        }
        val pending = "firstLoginPending" in row
        if (pending) check(activated && row["firstLoginPending"] == JsonPrimitive(true))
        val changed = "assignmentChanged" in row
        if (changed) check(activated && row["assignmentChanged"] == JsonPrimitive(true))
        val currentRole = row.identifier("role")
        val next = if ("confirmChatRole" in row) {
            row.identifier("confirmChatRole").also { check(changed && !pending && it != currentRole) }
        } else {
            null
        }
        val agent = row.identifier("agentId")
        val nextAgent = if ("confirmAgentId" in row) {
            row.identifier("confirmAgentId").also { check(next != null && it != agent) }
        } else {
            null
        }
        val scopes = row.personalScopes("scopes")
        val deadline = row["pairingRequestedUntil"]?.let {
            check(activated && !changed && !pending && MatrixOperatorConnection.PERSONAL_PAIRING !in scopes)
            val value = it as JsonPrimitive
            check(!value.isString)
            checkNotNull(value.longOrNull).also { time -> check(time > 0) }
        }
        val limited = if ("limitedScopes" in row) {
            check(activated && !pending && deadline == null && (!changed || next != null))
            row.personalScopes("limitedScopes").also { check(it.size < scopes.size && scopes.containsAll(it)) }
        } else {
            null
        }
        return EnrolledOperator(
            review = row.identifier("reviewId").also { check(ENROLLMENT_REVIEW_ID.matches(it)) },
            profile = row.identifier("profileId"),
            name = display.content,
            operator = row.identifier("operatorId").also { check(it.matches(Regex("[a-f0-9]{64}"))) },
            role = currentRole,
            agent = agent,
            confirmAgentId = nextAgent,
            scopes = scopes,
            pairingRequestedUntil = deadline,
            limitedScopes = limited,
            activated = activated,
            suspended = suspended,
            assignmentChanged = changed,
            confirmChatRole = next,
            firstLoginPending = pending,
        )
    }
}

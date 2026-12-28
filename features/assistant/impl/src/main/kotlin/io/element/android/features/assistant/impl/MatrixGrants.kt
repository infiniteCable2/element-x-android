/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

interface MatrixGrants {
    suspend fun reviewer(account: SessionId): Boolean?
    suspend fun inbox(account: SessionId): GrantInbox?
    suspend fun send(account: SessionId, command: GrantCommand): GrantEntry?
}

data class GrantInbox(
    val reviewer: Boolean,
    val entries: List<GrantEntry>,
    val approval: MatrixApproval = MatrixApproval.Independent,
)

class GrantEntry(
    val ref: String,
    val user: String,
    val device: String,
    val state: GrantState,
    val expires: Long,
    val confirmation: String? = null,
    val seconds: Int? = null,
)

enum class GrantState { Pending, Allowed, Revoked, Rejected }

enum class GrantAction { Request, Confirm, Review, Approve, Reject, Revoke }

class GrantCommand @JvmOverloads constructor(
    val action: GrantAction,
    val target: GrantEntry? = null,
    private val signature: String? = null,
) {
    fun body(now: Long): String = buildJsonObject {
        require((action == GrantAction.Confirm) == (signature != null))
        put("action", action.name.lowercase())
        if (signature != null) put("signature", signature)
        require((action == GrantAction.Request) == (target == null))
        if (target != null) {
            require(now < target.expires && reference.matches(target.ref))
            require(target.state == GrantState.Pending || (target.state == GrantState.Allowed && action == GrantAction.Revoke))
            put("ref", target.ref)
            if (action == GrantAction.Approve) {
                val proof = checkNotNull(target.confirmation)
                require(reference.matches(proof) && target.seconds != null)
                put("confirmation", proof)
            }
        }
    }.toString()
}

private val reference = Regex("[0-9a-f]{32}")
private val userSyntax = Regex("@[a-z0-9._=/+-]+:[!-~]+")
private val deviceSyntax = Regex("[!-~]{1,128}")
private val entryFields = setOf("ref", "user", "device", "right", "state", "remaining_ms")

private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.also { require(it.isString) }.content
private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.also { require(!it.isString) }.long

private fun grantEntry(row: JsonObject, user: String, started: Long, review: Boolean): GrantEntry {
    require(row.keys == if (review) entryFields + setOf("confirmation", "grant_seconds") else entryFields)
    require(row.string("right") == "accounts_read")
    val id = row.string("user")
    require(id.length <= 255 && id.matches(userSyntax) && id.substringAfter(':') == user.substringAfter(':'))
    val device = row.string("device").also { require(it.matches(deviceSyntax)) }
    val ref = row.string("ref").also { require(it.matches(reference)) }
    val state = GrantState.entries.single { it.name.lowercase() == row.string("state") }
    val lifetime = row.number("remaining_ms").also { require(it in 1..300_000L) }
    val proof = if (review) row.string("confirmation").also { require(it.matches(reference)) } else null
    val seconds = if (review) row.number("grant_seconds").also { require(it in 1..300L) }.toInt() else null
    return GrantEntry(ref, id, device, state, started + lifetime, proof, seconds)
}

fun decodeGrantInbox(body: String, user: String, device: String, started: Long, hint: Boolean): GrantInbox {
    val row = Json.parseToJsonElement(body).jsonObject
    val required = setOf("user", "device", "review")
    require(row.keys == if (hint) required else required + "entries")
    require(row["user"] == JsonPrimitive(user) && row["device"] == JsonPrimitive(device))
    val reviewer = row.getValue("review").jsonPrimitive.also { require(!it.isString) }.boolean
    if (hint) return GrantInbox(reviewer, emptyList())
    val entries = row.getValue("entries").jsonArray.map { grantEntry(it.jsonObject, user, started, false) }
    require(entries.size <= 24 && entries.map { it.ref }.distinct().size == entries.size)
    require(entries.all { if (reviewer) it.user != user else it.user == user && it.device == device })
    return GrantInbox(reviewer, entries)
}

fun decodeGrantResult(body: String, user: String, device: String, started: Long, command: GrantCommand): GrantEntry {
    val row = Json.parseToJsonElement(body).jsonObject
    val entry = grantEntry(row, user, started, command.action == GrantAction.Review)
    val target = command.target
    if (target != null) require(target.ref == entry.ref && target.user == entry.user && target.device == entry.device)
    require(when (command.action) {
        GrantAction.Request -> entry.user == user && entry.device == device && entry.state in setOf(GrantState.Pending, GrantState.Allowed)
        GrantAction.Confirm -> entry.user == user && entry.device == device && entry.state == GrantState.Allowed
        GrantAction.Review -> entry.user != user && entry.state == GrantState.Pending
        GrantAction.Approve -> entry.user != user && entry.state == GrantState.Allowed
        GrantAction.Reject -> entry.user != user && entry.state == GrantState.Rejected
        GrantAction.Revoke -> entry.state == GrantState.Revoked
    })
    return entry
}

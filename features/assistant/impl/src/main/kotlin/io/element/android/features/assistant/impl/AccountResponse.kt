/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.also { require(!it.isString) }.boolean

fun decodeAccounts(body: String, user: String, device: String, listing: Boolean, started: Long): MatrixAccounts.Page {
    val result = Json.parseToJsonElement(body).jsonObject
    val keys = setOf("user", "device", "accounts_read", "remaining_ms")
    require(result.keys == if (listing) keys + setOf("accounts", "more") else keys)
    require(result["user"] == JsonPrimitive(user) && result["device"] == JsonPrimitive(device) && result.flag("accounts_read"))
    val lifetime = result.getValue("remaining_ms").jsonPrimitive.also { require(!it.isString) }.long
    require(lifetime > 0)
    val expires = started + minOf(45_000L, lifetime)
    if (!listing) return MatrixAccounts.Page(expires, emptyList(), false)
    val rows = result.getValue("accounts").jsonArray
    val more = result.flag("more")
    require(rows.size <= 40 && (!more || rows.size == 40))
    val entries = rows.map {
        val row = it.jsonObject
        require(row.keys == setOf("id", "locked", "suspended", "deactivated"))
        val id = row.getValue("id").jsonPrimitive.also { require(it.isString) }.content
        require(id.matches(Regex("@[a-z0-9._=/+-]+:[!-~]+")) && id.length <= 255 && id.substringAfter(':') == user.substringAfter(':'))
        MatrixAccounts.Entry(id, row.flag("locked"), row.flag("suspended"), row.flag("deactivated"))
    }
    require(entries.distinctBy { it.id }.size == entries.size)
    return MatrixAccounts.Page(expires, entries, more)
}

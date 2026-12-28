/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val MANAGEMENT_DIRECTORY = "users.management.directory"

internal data class ManagementDirectory(val people: List<Person>, val agents: List<Agent>) {
    data class Person(
        val id: String,
        val name: String?,
        val owner: Boolean,
        val self: Boolean,
        val pending: Boolean,
        val assigned: String?,
        val role: String?,
        val source: String,
        val all: Boolean,
        val agents: List<String>?,
        val more: Int,
        val updatedAt: Long,
        val suspended: Boolean = false,
        val canSuspend: Boolean = false,
        val archived: Boolean = false,
    )

    data class Agent(val id: String, val name: String?, val model: String?, val origin: String)
}

internal suspend fun readManagementDirectory(session: AssistantOperatorSession): ManagementDirectory {
    check(MANAGEMENT_DIRECTORY in session.methods)
    val people = linkedMapOf<String, ManagementDirectory.Person>()
    val agents = linkedMapOf<String, ManagementDirectory.Agent>()
    val cursors = mutableSetOf<String>()
    var incomplete: ManagementDirectory.Person? = null
    val agentIds = linkedSetOf<String>()
    var after: String? = null
    do {
        val page = session.request(MANAGEMENT_DIRECTORY, buildJsonObject { after?.let { put("after", it) } }) as JsonObject
        check(page.keys.all { it == "entries" || it == "next" })
        val entries = page.getValue("entries") as JsonArray
        check(entries.size in 1..4)
        for (entry in entries) {
            val row = entry as JsonObject
            val id = row.identifier("id")
            val name = row.label("name")
            val kind = row.identifier("kind")
            val pending = incomplete
            if (pending != null) {
                // A list may span pages. Never publish a partial or mixed profile.
                check(kind == "agentAccess" && id == pending.id)
                check(row.keys == setOf("kind", "id", "offset", "agents", "more"))
                val offset = row.count("offset")
                check(offset == agentIds.size)
                val part = row.agentIds()
                val remaining = pending.more - part.size
                check(part.size == minOf(pending.more, 8) && row.count("more") == remaining)
                check(part.all { agentIds.add(it) })
                if (remaining == 0) {
                    people[id] = pending.copy(agents = agentIds.toList(), more = 0)
                    agentIds.clear()
                    incomplete = null
                } else {
                    incomplete = pending.copy(more = remaining)
                }
                continue
            }
            when (kind) {
                "person" -> {
                    check(row.keys.all { it in personFields })
                    val all = row.boolean("allAgents", false)
                    val allowed = row["agents"]?.let {
                        check(!all)
                        row.agentIds()
                    }
                    val more = if (allowed == null) {
                        check("more" !in row)
                        0
                    } else {
                        checkNotNull(row.scalar("more").intOrNull).also { check(it == 0 || (it > 0 && allowed.size == 8)) }
                    }
                    val source = row.identifier("roleSource")
                    check(source in setOf("assigned", "githubLogin", "default"))
                    val role = row.label("role")
                    val assigned = row.label("assignedRole")
                    check(source != "assigned" || (role != null && role == assigned))
                    val suspended = row.boolean("suspended", false)
                    val archived = row.boolean("archived", false)
                    check(!archived || suspended)
                    val person = ManagementDirectory.Person(
                        id, name, row.boolean("owner"), row.boolean("self"), row.boolean("pending"),
                        assigned, role, source, all, allowed, more,
                        checkNotNull(row.scalar("updatedAt").longOrNull).also { check(it >= 0) },
                        suspended, row.boolean("canSuspend", false), archived,
                    )
                    check(people.put(id, person) == null)
                    if (more > 0) {
                        incomplete = person
                        agentIds.addAll(checkNotNull(allowed))
                    }
                }
                "agent" -> {
                    check(row.keys.all { it in agentFields })
                    val origin = row.identifier("origin")
                    val model = row.label("model")
                    check(origin in setOf("agent", "default", "external"))
                    check(model == null || (origin != "external" && model.length <= 192 && model.matches(modelId) && "//" !in model))
                    check(agents.put(id, ManagementDirectory.Agent(id, name, model, origin)) == null)
                }
                else -> error("Unexpected directory entry")
            }
        }
        after = if ("next" in page) page.identifier("next").also {
            check(entries.size == 4 && ENROLLMENT_REVIEW_ID.matches(it) && cursors.add(it) && cursors.size < 256)
        } else null
    } while (after != null)
    check(incomplete == null)
    return ManagementDirectory(people.values.toList(), agents.values.toList())
}

private fun JsonObject.agentIds(): List<String> {
    val items = getValue("agents") as JsonArray
    check(items.size <= 8)
    return items.map { JsonObject(mapOf("id" to it)).identifier("id") }.also { check(it.distinct().size == it.size) }
}

private val agentFields = setOf("kind", "id", "name", "origin", "model")
private val personFields = setOf(
    "kind", "id", "name", "updatedAt", "self", "owner", "pending", "suspended", "archived", "canSuspend", "assignedRole", "role", "roleSource", "allAgents", "agents", "more",
)
private val modelId = Regex("""[\w.+-]+/[\w.+:/-]{1,160}""")

private fun JsonObject.label(key: String) = get(key)?.let {
    check(it is JsonPrimitive && it.isString)
    it.content.also { label ->
        check(label.length in 1..256 && label.isNotBlank() && label.trim() == label)
        check(label.none { c -> c.isISOControl() || c.category == CharCategory.FORMAT })
    }
}

private fun JsonObject.scalar(key: String) = (getValue(key) as JsonPrimitive).also { check(!it.isString) }
private fun JsonObject.boolean(key: String, default: Boolean? = null): Boolean =
    if (key in this) checkNotNull(scalar(key).booleanOrNull) else checkNotNull(default)

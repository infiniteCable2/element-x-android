/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class GatewayReport(val method: String) {
    Health("health"),
    Agents("agents.list"),
    Models("models.list"),
    Skills("skills.status"),
    Channels("channels.status"),
    Automations("cron.list"),
    Scheduler("cron.status");

    data class Row(val name: String, val detail: String? = null, val available: Boolean? = null)
    data class Snapshot(val rows: List<Row>, val version: String?, val updatedAt: Long, val hasMore: Boolean = false)

    suspend fun read(session: AssistantOperatorSession): Snapshot {
        require(method in session.methods)
        val skillsSession = if (this == Skills) {
            val agents = session.request("agents.list", buildJsonObject {}) as JsonObject
            val id = requireNotNull(agents.string("defaultId"))
            require(agents.rows("agents").any { it.string("id") == id })
            val main = requireNotNull(agents.string("mainKey"))
            "agent:$id:$main"
        } else {
            null
        }
        val params = buildJsonObject {
            when (this@GatewayReport) {
                Channels, Health -> put("probe", false)
                Models -> {
                    put("view", "configured")
                    put("preparedOnly", true)
                }
                Skills -> put("sessionKey", requireNotNull(skillsSession))
                Automations -> {
                    put("compact", true)
                    put("lastRunStatus", "error")
                    put("limit", 30)
                    put("offset", 0)
                }
                else -> Unit
            }
        }
        val payload = session.request(method, params) as JsonObject
        val rows = when (this) {
            Health -> listOf(Row("Gateway", available = payload.flag("ok")))
            Scheduler -> listOf(Row("Cron", available = payload.flag("enabled")))
            Agents -> payload.rows("agents").map { agent ->
                Row(agent.string("name") ?: requireNotNull(agent.string("id")), (agent["model"] as? JsonObject)?.string("primary") ?: agent.string("status"))
            }
            Models -> payload.rows("models").map { Row(it.string("name") ?: requireNotNull(it.string("id")), it.string("provider")) }
            Skills -> payload.rows("skills").map { Row(requireNotNull(it.string("name")), available = it.flag("eligible")) }
            Channels -> (payload.getValue("channelAccounts") as JsonObject).flatMap { (channel, accounts) ->
                (accounts as JsonArray).map { raw ->
                    val account = raw as JsonObject
                    Row(channel, account.string("name") ?: account.string("accountId"), account.flag("connected") ?: account.flag("running"))
                }
            }
            Automations -> payload.rows("jobs").map { job ->
                val state = job["state"] as? JsonObject
                Row(requireNotNull(job.string("name")), listOfNotNull(
                    job.string("lastRunStatus") ?: state?.string("lastRunStatus"),
                    job.string("lastRunError") ?: state?.string("lastError") ?: state?.string("lastErrorReason")
                ).joinToString(" · "))
            }
        }
        return Snapshot(rows, session.gatewayVersion, System.currentTimeMillis(), payload.flag("hasMore") == true)
    }

    private fun JsonObject.rows(key: String) = (getValue(key) as JsonArray).map { it as JsonObject }
    private fun JsonObject.flag(key: String) = when (this[key]) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false
        else -> null
    }
}

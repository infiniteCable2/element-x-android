/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull

internal const val MANAGEMENT_STATUS = "users.management.status"

internal data class GatewayStatus(
    val sampledAtMs: Long,
    val readiness: Readiness?,
    val model: Model?,
    val eventLoop: EventLoop?,
    val rssBytes: Long?,
    val recentCrashes: Long,
    val hotReload: Boolean?,
    val configState: ConfigState?,
    val dashboard: String? = null,
) {
    enum class ConfigState { Settled, Unsettled, RestartPending }

    data class Readiness(
        val uptimeMs: Long,
        val coreReady: Boolean,
        val ready: Boolean,
        val failing: Long,
        val degraded: Long,
        val suppressed: Long,
        val stateDatabaseFailure: Boolean,
        val agentDatabaseRefusals: Long,
    )

    data class Model(val degraded: Boolean, val pendingAgents: Long)
    data class EventLoop(val degraded: Boolean, val delayP99Ms: Long)
}

internal suspend fun readGatewayStatus(session: AssistantOperatorSession): GatewayStatus {
    check(MANAGEMENT_STATUS in session.methods)
    val raw = session.request(MANAGEMENT_STATUS, buildJsonObject {})
    return decodeGatewayStatus(raw).copy(dashboard = session.controlUiUrl)
}

internal fun decodeGatewayStatus(raw: JsonElement): GatewayStatus {
    val root = raw.exact("sampledAtMs", "readiness", "model", "eventLoop", "rssBytes", "recentCrashes", "hotReload", "configState")
    val readiness = root.signal("readiness")?.let {
        val fields = it.exact("uptimeMs", "coreReady", "ready", "failing", "degraded", "suppressed", "stateDatabaseFailure", "agentDatabaseRefusals")
        GatewayStatus.Readiness(
            uptimeMs = fields.measure("uptimeMs"),
            coreReady = fields.flag("coreReady"),
            ready = fields.flag("ready"),
            failing = fields.measure("failing"),
            degraded = fields.measure("degraded"),
            suppressed = fields.measure("suppressed"),
            stateDatabaseFailure = fields.flag("stateDatabaseFailure"),
            agentDatabaseRefusals = fields.measure("agentDatabaseRefusals"),
        ).also { snapshot ->
            check(!snapshot.ready || (snapshot.coreReady && snapshot.failing == 0L))
            check(!snapshot.coreReady || (!snapshot.stateDatabaseFailure && snapshot.agentDatabaseRefusals == 0L))
        }
    }
    return GatewayStatus(
        sampledAtMs = root.measure("sampledAtMs").also { check(it in 1..253402300799999L) },
        readiness = readiness,
        model = root.signal("model")?.let {
            val fields = it.exact("degraded", "pendingAgents")
            GatewayStatus.Model(fields.flag("degraded"), fields.measure("pendingAgents"))
        },
        eventLoop = root.signal("eventLoop")?.let {
            val fields = it.exact("degraded", "delayP99Ms")
            GatewayStatus.EventLoop(fields.flag("degraded"), fields.measure("delayP99Ms"))
        },
        rssBytes = root.signal("rssBytes")?.let { root.measure("rssBytes") },
        recentCrashes = root.measure("recentCrashes"),
        configState = when (root.getValue("configState")) {
            JsonNull -> null
            JsonPrimitive("settled") -> GatewayStatus.ConfigState.Settled
            JsonPrimitive("unsettled") -> GatewayStatus.ConfigState.Unsettled
            JsonPrimitive("restart_pending") -> GatewayStatus.ConfigState.RestartPending
            else -> error("Invalid configuration state")
        },
        hotReload = root.signal("hotReload")?.let { root.flag("hotReload") },
    )
}

private fun JsonElement.exact(vararg names: String): JsonObject {
    check(this is JsonObject && keys == names.toSet())
    return this
}

private fun JsonObject.signal(key: String) = getValue(key).takeUnless { it === JsonNull }

private fun JsonObject.scalar(key: String) = (getValue(key) as JsonPrimitive).also { check(!it.isString) }

private fun JsonObject.measure(key: String) = checkNotNull(scalar(key).longOrNull).also { check(it >= 0) }

private fun JsonObject.flag(key: String) = checkNotNull(scalar(key).booleanOrNull)

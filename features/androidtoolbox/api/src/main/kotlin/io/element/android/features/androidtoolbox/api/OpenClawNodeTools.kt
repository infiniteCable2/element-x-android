/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.time.TimeSource

/**
 * OpenClaw's native node.pluginTools.update / node.invoke.request / node.invoke.result shapes.
 * The transport must authenticate and bind [nodeId] and this session before calling this adapter.
 * This is not an authentication mechanism or a Matrix command transport.
 */
class OpenClawNodeTools(
    private val nodeId: String,
    private val session: AndroidToolSession,
    private val catalogSession: AndroidToolSession = session,
    private val publicActivity: (Int) -> JsonObject? = { null },
) {
    private val mutex = Mutex()
    private val requests = mutableMapOf<String, CompletedRequest>()

    private data class CompletedRequest(val request: JsonObject, val reply: JsonObject, val canDisclose: (suspend () -> Boolean)? = null)

    init {
        require(nodeId.isNotBlank())
    }

    /** Params for the native node.pluginTools.update method; replaces the previous catalog. */
    suspend fun catalog(): JsonObject = buildJsonObject {
        put("tools", buildJsonArray {
            catalogSession.catalog().forEach { tool ->
                add(buildJsonObject {
                    put("pluginId", tool.nodePluginId)
                    put("name", tool.command.replace('.', '_'))
                    put("command", tool.command)
                    put("description", tool.description)
                    put("parameters", tool.parameters)
                    tool.activityLabel?.let(publicActivity)?.let { put("publicActivity", it) }
                })
            }
        })
    }

    internal suspend fun shouldRenewReadLink(): Boolean = mutex.withLock { requests.size >= MAX_REQUESTS - READ_LINK_RESERVE }

    /** Payload of node.invoke.request in, params for node.invoke.result out. */
    suspend fun invoke(
        request: JsonObject,
        deadline: OpenClawInvokeDeadline? = null,
        catalogReady: Boolean = true,
        readLinkDraining: Boolean = false,
    ): JsonObject? {
        val received = TimeSource.Monotonic.markNow()
        return mutex.withLock {
            val id = request.text("id") ?: return@withLock null
            requests[id]?.let { (original, response) ->
                return@withLock if (original == request) response else result(id, failure("INVALID_REQUEST", "This invocation ID was already used."))
            }
            if (requests.size >= MAX_REQUESTS) return@withLock result(id, failure("UNAVAILABLE", "The invocation limit was reached."))
            val command = request.text("command")
            val key = if ("idempotencyKey" in request) request.text("idempotencyKey") else id
            val timeout = (request["timeoutMs"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            val params = try {
                if ("paramsJSON" !in request || request["paramsJSON"] == JsonNull) {
                    JsonObject(emptyMap())
                } else {
                    request.text("paramsJSON")?.takeIf { it.length <= MAX_PARAMS }?.let(Json::parseToJsonElement) as? JsonObject
                }
            } catch (_: SerializationException) {
                null
            }
            val invalid = request.keys.any { it !in REQUEST_KEYS } || request.text("nodeId") != nodeId || command == null || key == null ||
                params == null || ("timeoutMs" in request && (timeout == null || timeout < 0)) ||
                ("sessionKey" in request && request.text("sessionKey") == null)
            if (invalid) return@withLock result(id, failure("INVALID_REQUEST", "Invalid native node invocation."))
            if (!catalogReady) return@withLock result(id, failure("NODE_NOT_READY", "The gateway has not acknowledged the tool catalog yet."))
            if (readLinkDraining) return@withLock result(id, failure("NODE_NOT_READY", "The read link is being renewed."))
            // Reserve before dispatch: a cancelled handoff must not become an automatic retry.
            requests[id] = CompletedRequest(request, result(id, failure("UNAVAILABLE", "The operation was interrupted; its outcome is unknown.")))
            try {
                val remaining = listOfNotNull(
                    timeout?.takeIf { it > 0 }?.let { (it - received.elapsedNow().inWholeMilliseconds).coerceAtLeast(0) },
                    deadline?.remainingMs(),
                ).minOrNull()
                val execution = if (remaining == null) {
                    session.execute(checkNotNull(key), checkNotNull(command), checkNotNull(params))
                } else {
                    withTimeoutOrNull(remaining) { session.execute(checkNotNull(key), checkNotNull(command), checkNotNull(params)) }
                }
                val response = when (execution) {
                    is AndroidToolResult.Success -> buildJsonObject {
                        put("ok", true)
                        put("payload", execution.payload)
                    }
                    is AndroidToolResult.Failure -> failure(execution.reason.name, execution.message)
                    null -> if (remaining == 0L) {
                        failure("DEADLINE_EXPIRED", "Android did not perform the action because the request expired before execution.")
                    } else {
                        failure("TIMEOUT", "The request expired during execution. The outcome is unknown.")
                    }
                }
                val reply = result(id, response)
                val canDisclose = (execution as? AndroidToolResult.Success)?.canDisclose
                val savedReply = if (canDisclose == null) reply else {
                    result(id, failure(privateReadingAlreadyDelivered.reason.name, privateReadingAlreadyDelivered.message))
                }
                requests[id] = CompletedRequest(request, savedReply, canDisclose)
                reply
            } catch (error: CancellationException) {
                throw error
            }
        }
    }

    /** Recheck private readings after checking the peer and immediately before the transport handoff. */
    internal suspend fun authorizeReply(reply: JsonObject): JsonObject {
        if (reply["ok"] != JsonPrimitive(true)) return reply
        val id = checkNotNull(reply.text("id"))
        val canDisclose = mutex.withLock { requests[id]?.canDisclose }
        val authorized = try {
            canDisclose?.invoke() != false
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
        return if (!authorized) {
            result(id, failure("NOT_AUTHORIZED", "This reading is no longer authorized for delivery."))
        } else {
            reply
        }
    }

    private fun result(id: String, content: JsonObject) = buildJsonObject {
        put("id", id)
        put("nodeId", nodeId)
        content.forEach { (key, value) -> put(key, value) }
    }

    private fun failure(code: String, message: String) = buildJsonObject {
        put("ok", false)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
        })
    }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

    private companion object {
        const val MAX_REQUESTS = 128
        const val READ_LINK_RESERVE = 8
        const val MAX_PARAMS = 16_384
        val REQUEST_KEYS = setOf("id", "nodeId", "command", "paramsJSON", "timeoutMs", "idempotencyKey", "sessionKey")
    }
}

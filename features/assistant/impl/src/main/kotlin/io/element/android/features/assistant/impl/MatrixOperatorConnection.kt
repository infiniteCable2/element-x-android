/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.os.SystemClock
import io.element.android.features.androidtoolbox.api.MatrixNodeCarrier
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentityStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceTokenSlot
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorBootstrapInvalid
import io.element.android.features.assistant.api.OperatorConfirmationRequired
import io.element.android.features.assistant.api.OperatorResponseParts
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.assistant.api.PairingUpgradeRejected
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.util.UUID

internal class InventoryUpdateDenied : IllegalStateException("Inventory update denied")

/** One bounded foreground operation over a verified device channel. A failed operation is never replayed here. */
class MatrixOperatorConnection(
    private val target: OperatorTarget,
    private val channel: EncryptedDeviceChannel,
    private val identity: OpenClawDeviceIdentityStore,
    private val credentials: OpenClawDeviceAuthStore,
    private val appVersion: String,
    elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val checkTarget: suspend () -> Unit,
) {
    private var supportsResponseParts = false
    private val carrier = MatrixNodeCarrier(target.room.value, elapsedRealtime)

    suspend fun <T> use(bootstrap: String?, recoverPairing: Boolean = false, action: suspend (AssistantOperatorSession) -> T): T = coroutineScope {
        val incoming = channel.messages.map { message ->
            check(message.eventType == EVENT_TYPE)
            carrier.receive(message.contentJson)
        }.produceIn(this)
        try {
            val session = withTimeout(20_000L) {
                checkTarget()
                channel.awaitReady()
                check(channel.isActive)
                channel.send(EVENT_TYPE, carrier.open()).getOrThrow()
                val event = next(incoming)
                check(event.string("type") == "event" && event.string("event") == "connect.challenge")
                val challenge = event.getValue("payload") as JsonObject
                check(challenge["matrixOperatorV1"] == JsonPrimitive(true))
                supportsResponseParts = challenge["matrixOperatorResponsePartsV1"] == JsonPrimitive(true)
                authenticate(challenge, bootstrap, recoverPairing, incoming)
            }
            val lease = launch {
                var sequence = 0L
                while (true) {
                    delay(10_000L)
                    checkTarget()
                    channel.send(EVENT_TYPE, carrier.heartbeat(sequence++)).getOrThrow()
                }
            }
            try {
                action(session)
            } finally {
                lease.cancel()
            }
        } finally {
            try {
                withContext(NonCancellable) {
                    withTimeoutOrNull(1_500L) { carrier.close()?.let { channel.send(EVENT_TYPE, it) } }
                }
            } finally {
                incoming.cancel()
            }
        }
    }

    private suspend fun authenticate(
        challenge: JsonObject,
        bootstrap: String?,
        recoverPairing: Boolean,
        incoming: ReceiveChannel<MatrixNodeCarrier.Incoming>,
    ): AssistantOperatorSession {
        val local = identity.loadOrCreate().getOrThrow()
        // The separate signing identity is scoped to the complete account/room/peer-device tuple.
        val slot = OpenClawDeviceTokenSlot(target.device.value, local.deviceId, "operator")
        val saved = credentials.loadEntry(slot).getOrThrow()
        val token = requireNotNull(bootstrap ?: saved?.token) { "Operator pairing required" }
        val requested = when {
            recoverPairing -> {
                require(bootstrap != null)
                SUPPORTED_SCOPES.sorted()
            }
            bootstrap != null -> INITIAL_SCOPES
            else -> requireNotNull(saved).scopes
        }
        require(requested.isNotEmpty() && requested.all { it in SUPPORTED_SCOPES })
        val timestamp = (challenge["ts"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: error("Invalid challenge")
        val nonce = requireNotNull(challenge.string("nonce")).also { require(it.isNotBlank()) }
        val proof = identity.signV3(OpenClawDeviceAuthClaim(
            "openclaw-android",
            "ui",
            "operator",
            requested,
            timestamp,
            token,
            nonce,
            "android",
            "phone",
        )).getOrThrow()
        check(proof.id == local.deviceId && proof.publicKey == local.publicKey)
        val params = buildJsonObject {
            put("minProtocol", 4)
            put("maxProtocol", 4)
            put("client", buildJsonObject {
                put("id", "openclaw-android")
                put("mode", "ui")
                put("platform", "android")
                put("deviceFamily", "phone")
                put("version", appVersion)
            })
            put("role", "operator")
            put("caps", JsonArray(buildList {
                add(JsonPrimitive("matrix.operator.v1"))
                if (supportsResponseParts) add(JsonPrimitive("matrix.operator.responseParts.v1"))
            }))
            put("scopes", JsonArray(requested.map(::JsonPrimitive)))
            put("auth", buildJsonObject { put(if (bootstrap == null) "deviceToken" else "bootstrapToken", token) })
            put("device", buildJsonObject {
                put("id", proof.id)
                put("publicKey", proof.publicKey)
                put("signature", proof.signature)
                put("signedAt", proof.signedAt)
                put("nonce", proof.nonce)
            })
        }
        val hello = call("connect", params, incoming) as JsonObject
        check(hello.string("type") == "hello-ok" && hello["protocol"] == JsonPrimitive(4))
        val auth = hello.getValue("auth") as JsonObject
        if (bootstrap != null) check(auth.string("method") == "bootstrap-token")
        val granted = auth.strings("scopes")
        check(auth.string("role") == "operator" && requested.containsAll(granted) && granted.isNotEmpty())
        val features = hello.getValue("features") as JsonObject
        val advertised = features.strings("methods").toSet()
        supportsResponseParts =
            supportsResponseParts && (features["capabilities"] as? JsonArray)?.contains(JsonPrimitive("matrix.operator.responseParts.v1")) == true
        if (bootstrap != null) check(advertised.isEmpty() && granted.toSet() == requested.toSet())
        checkTarget()
        val returned = auth.string("deviceToken") ?: if (bootstrap == null) token else error("Missing operator grant")
        check(credentials.saveToken(slot, returned, granted, saved?.token).getOrThrow())
        return object : AssistantOperatorSession {
            private val writer = Mutex()
            override val operatorId = local.deviceId
            override val gatewayVersion = (hello["server"] as? JsonObject)?.string("version")
            override val controlUiUrl = hello.string("controlUiUrl")?.let(::trustedDashboard)
            override val canRequestPairingAccess = bootstrap == null && "operator.pairing" !in granted &&
                advertised.containsAll(listOf("device.scopes.requestUpgrade", "device.scopes.waitUpgrade"))
            override suspend fun requestPairingAccess() = writer.withLock {
                check(canRequestPairingAccess)
                val desired = (granted + "operator.pairing").distinct().sorted()
                val pending = withTimeout(15_000L) {
                    call("device.scopes.requestUpgrade", buildJsonObject { put("scopes", JsonArray(desired.map(::JsonPrimitive))) }, incoming) as JsonObject
                }
                val id = requireNotNull(pending.string("requestId")).also { require(it.isNotBlank()) }
                val outcome = withTimeout(120_000L) {
                    call("device.scopes.waitUpgrade", buildJsonObject { put("requestId", id) }, incoming) as JsonObject
                }
                check(outcome.string("requestId") == id)
                if (outcome.string("status") == "rejected") throw PairingUpgradeRejected()
                check(outcome.string("status") == "approved")
                val scopes = outcome.strings("scopes")
                check(scopes.toSet() == desired.toSet())
                checkTarget()
                val nextToken = requireNotNull(outcome.string("deviceToken")).also { require(it.isNotBlank()) }
                check(credentials.saveToken(slot, nextToken, scopes, returned).getOrThrow())
            }
            override val methods = advertised.filterTo(mutableSetOf()) { method -> METHOD_SCOPES[method] in granted }
            override suspend fun request(method: String, parameters: JsonObject): JsonElement = writer.withLock {
                require(method in methods)
                withTimeout(15_000L) { call(method, parameters, incoming) }
            }
        }
    }

    private suspend fun call(method: String, params: JsonObject, incoming: ReceiveChannel<MatrixNodeCarrier.Incoming>): JsonElement {
        val id = UUID.randomUUID().toString()
        val request = buildJsonObject {
            put("type", "req")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        checkTarget()
        check(channel.isActive)
        channel.send(EVENT_TYPE, carrier.frame(request)).getOrThrow()
        val parts = OperatorResponseParts(id)
        while (true) {
            val frame = next(incoming)
            val response = when {
                frame.string("type") == "event" && frame.string("event") == "matrix.operator.responsePart" -> {
                    check(supportsResponseParts)
                    parts.append(frame.getValue("payload") as JsonObject) ?: continue
                }
                frame.string("type") == "event" -> continue
                else -> frame.also { check(!parts.started) }
            }
            check(response.string("type") == "res" && response.string("id") == id)
            check(channel.isActive)
            checkTarget()
            if (response["ok"] == JsonPrimitive(false)) {
                val error = response["error"] as? JsonObject
                if (method == "connect") {
                    if ((error?.get("details") as? JsonObject)?.string("code") == "AUTH_BOOTSTRAP_TOKEN_INVALID") throw OperatorBootstrapInvalid()
                    if (error?.string("code") == "NOT_PAIRED") throw OperatorConfirmationRequired()
                }
                if (method == UPDATE_INVENTORY && error != null) {
                    val code = error.string("code")
                    val detail = (error["details"] as? JsonObject)?.string("code")
                    // Other invalid requests do not prove that the write was rejected before commit.
                    if (code == "FORBIDDEN" || (code == "INVALID_REQUEST" && detail == "DEVICE_INVENTORY_CHANGED")) {
                        throw InventoryUpdateDenied()
                    }
                }
            }
            check(response["ok"] == JsonPrimitive(true)) { "Gateway declined operator request" }
            return response.getValue("payload")
        }
    }

    private suspend fun next(incoming: ReceiveChannel<MatrixNodeCarrier.Incoming>): JsonObject {
        while (true) {
            when (val item = incoming.receive()) {
                is MatrixNodeCarrier.Incoming.Frame -> return item.value
                MatrixNodeCarrier.Incoming.Ignored, is MatrixNodeCarrier.Incoming.Heartbeat -> continue
                MatrixNodeCarrier.Incoming.Closed, MatrixNodeCarrier.Incoming.Invalid -> error("Operator connection closed")
            }
        }
    }

    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.strings(key: String) = (getValue(key) as JsonArray).map { (it as JsonPrimitive).also { value -> require(value.isString) }.content }

    companion object {
        internal fun trustedDashboard(value: String): String? = runCatching { URI(value) }.getOrNull()?.takeIf {
            it.scheme.equals("https", ignoreCase = true) && !it.host.isNullOrBlank() &&
                it.rawUserInfo == null && it.rawQuery == null && it.rawFragment == null
        }?.toASCIIString()

        const val EVENT_TYPE = "io.openclaw.operator"
        private val INITIAL_SCOPES = listOf("operator.approvals", "operator.questions", "operator.read")
        private val SUPPORTED_SCOPES = INITIAL_SCOPES + "operator.pairing"
        private val METHOD_SCOPES = buildMap {
            for (method in listOf(
                    "approval.get",
                    "approval.resolve",
                    "approval.history",
                    "exec.approval.list",
                    "plugin.approval.list",
                    "openclaw.approval.list"
                )) {
                put(method, "operator.approvals")
            }
            for (method in listOf("question.list", "question.get", "question.resolve")) put(method, "operator.questions")
            for (method in listOf(
                    "health",
                    "status",
                    "node.list",
                    NODE_STATUS,
                    LIST_INVENTORY,
                    "agents.list",
                    "models.list",
                    "skills.status",
                    "channels.status",
                    "cron.list",
                    "cron.status"
                )) {
                put(method, "operator.read")
            }
            for (prefix in listOf("device.pair", "node.pair")) {
                for (suffix in listOf("list", "approve", "reject", "remove")) put("$prefix.$suffix", "operator.pairing")
            }
            put("device.token.revoke", "operator.pairing")
            put(UPDATE_INVENTORY, "operator.pairing")
            put(NODE_SETUP, "operator.pairing")
            put("device.pair.rename", "operator.pairing")
            put("node.rename", "operator.pairing")
        }
    }
}

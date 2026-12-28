/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.os.SystemClock
import io.element.android.features.androidtoolbox.api.MatrixNodeCarrier
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceProof
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentity
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentityStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceTokenSlot
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorBootstrapInvalid
import io.element.android.features.assistant.api.OperatorConfirmationRequired
import io.element.android.features.assistant.api.OperatorResponseParts
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.assistant.api.PairingUpgradeRejected
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.util.UUID

internal class OperatorSignInDenied : IllegalStateException("Gateway declined operator login")
internal class ManagementReviewEnded : IllegalStateException("Management session no longer confirmed")
internal class ManagementStartDenied : IllegalStateException("Gateway declined management login")
internal class NodeStatusDenied : IllegalStateException("Node status denied")
internal class InventoryUpdateDenied : IllegalStateException("Inventory update denied")

/** One bounded foreground operation over a verified device channel. A failed operation is never replayed here. */
class MatrixOperatorConnection(
    private val target: OperatorTarget,
    private val channel: EncryptedDeviceChannel,
    private val identity: OpenClawDeviceIdentityStore,
    private val credentials: OpenClawDeviceAuthStore,
    private val appVersion: String,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val checkTarget: suspend () -> Unit,
) {
    private val disconnected = CompletableDeferred<Unit>()
    private var supportsResponseParts = false
    private val carrier = MatrixNodeCarrier(target.room.value, elapsedRealtime)

    suspend fun <T> use(bootstrap: String?, recoverPairing: Boolean = false, action: suspend (AssistantOperatorSession) -> T): T =
        useLink(bootstrap, recoverPairing, null, action = action)

    private suspend fun AssistantOperatorSession.checkRegistration(id: String): Boolean {
        val response = request("users.management.begin", buildJsonObject {
            put("confirmationId", id)
            put("checkOnly", true)
        })
        return response == buildJsonObject { put("registered", true) }
    }

    // A previous signed login is only a hint. Check its current binding without starting a proof.
    internal suspend fun inspectManagement(
        expectedOperator: String,
        confirmedKey: String?,
        checkForeground: () -> Unit,
    ) = useLink(null, false, checkForeground) { link ->
        check(link.operatorId == expectedOperator && channel.isActive)
        checkTarget()
        checkForeground()
        val registered = confirmedKey?.takeIf { id ->
            try {
                link.checkRegistration(id)
            } catch (_: ManagementStartDenied) {
                false
            }
        }
        checkTarget()
        checkForeground()
        check(channel.isActive)
        ManagementOffer(expectedOperator, link.methods.intersect(MANAGEMENT_ACTIONS), registered)
    }

    /** A fresh link per foreground operation. The caller cancels its job on lock or background. */
    internal suspend fun <T> useManagement(
        registered: OpenClawDeviceIdentity,
        checkForeground: () -> Unit,
        confirmAndSign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof,
        confirmChange: suspend (String, JsonObject, OpenClawDeviceAuthClaim) -> OpenClawDeviceProof = { _, _, claim -> confirmAndSign(claim) },
        beforeWrite: () -> Unit = {},
        action: suspend (AssistantOperatorSession) -> T,
    ): T = useLink(null, false, checkForeground) { link ->
        val personal = checkNotNull(identity.loadExisting().getOrThrow())
        check(link.operatorId == personal.deviceId)
        suspend fun authorize(
            change: JsonObject?,
            sign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof,
        ): Pair<JsonObject, JsonObject> = withTimeout(30_000L) {
            val challenge = link.request("users.management.begin", buildJsonObject {
                put("confirmationId", registered.deviceId)
                if (change != null) put("action", change)
            }) as JsonObject
            val prompt = ManagementConfirmation(challenge, registered, personal, appVersion, elapsedRealtime, change != null) {
                checkTarget()
                check(channel.isActive)
                checkForeground()
            }
            val proof = try {
                whileConnected { prompt.confirm(sign) }
            } finally {
                prompt.close()
            }
            challenge to (link.request("users.management.confirm", proof) as JsonObject)
        }
        val started = elapsedRealtime()
        val (challenge, receipt) = authorize(null, confirmAndSign)
        val reads = receipt.strings("readOperations").toSet()
        require(reads.isNotEmpty())
        val expires = (receipt["expiresAtMs"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        val lifetime = requireNotNull(expires) - challenge.timestamp()
        require(lifetime in 1L..300_000L)
        val remaining = lifetime - (elapsedRealtime() - started)
        check(remaining in 1L..lifetime)
        var open = true
        val operation = Mutex()
        val session = object : AssistantOperatorSession {
            override val channelAccountId = link.channelAccountId
            override val operatorId = personal.deviceId
            override val methods = link.methods.intersect(MANAGEMENT_ACTIONS)
            override val controlUiUrl = link.controlUiUrl.takeIf { MANAGEMENT_STATUS in methods }
            override suspend fun request(method: String, parameters: JsonObject): JsonElement = operation.withLock {
                require(method in methods && method in MANAGEMENT_ACTIONS)
                check(open && !disconnected.isCompleted && elapsedRealtime() - started in 0L until lifetime)
                val operationName = parameters.string("operation")?.let { "$method:$it" } ?: method
                if (operationName !in reads) {
                    val change = buildJsonObject {
                        put("method", method)
                        put("params", parameters)
                    }
                    val result = try {
                        authorize(change) { claim -> confirmChange(method, parameters, claim) }.second
                    } catch (_: ManagementStartDenied) {
                        throw ManagementReviewEnded()
                    }
                    check(result == buildJsonObject { put("confirmed", true) })
                    checkForeground()
                    check(open && !disconnected.isCompleted && elapsedRealtime() - started in 0L until lifetime)
                    beforeWrite()
                }
                link.request(method, parameters)
            }
        }
        try {
            withTimeout(remaining) {
                whileConnected {
                    // Only probe while waiting for input. Never queue a check behind a write or
                    // let a waiting confirmation through after a failed check.
                    val monitor = launch {
                        while (true) {
                            delay(GATEWAY_SNAPSHOT_MS)
                            if (!operation.tryLock()) continue
                            try {
                                if (!link.checkRegistration(registered.deviceId)) throw ManagementReviewEnded()
                            } catch (_: Exception) {
                                currentCoroutineContext().ensureActive()
                                open = false
                                throw ManagementReviewEnded()
                            } finally {
                                operation.unlock()
                            }
                        }
                    }
                    try {
                        action(session)
                    } finally {
                        monitor.cancel()
                    }
                }
            }
        } finally {
            open = false
            // Cancellation always closes the underlying transport. Never retry a pending write.
            if (channel.isActive && !disconnected.isCompleted) {
                withTimeoutOrNull(1_500L) {
                    try {
                        link.request("users.management.close", buildJsonObject {})
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // The outer finally closes the transport. Keep the confirmed result.
                    }
                }
            }
        }
    }

    // During device confirmation and review there may be no RPC reading the next frame.
    private suspend fun <T> whileConnected(action: suspend () -> T): T = coroutineScope {
        check(!disconnected.isCompleted && channel.isActive)
        val watcher = launch {
            disconnected.await()
            error("Management connection closed")
        }
        try {
            action()
        } finally {
            watcher.cancel()
        }
    }

    private suspend fun <T> withTransport(
        block: suspend (ReceiveChannel<MatrixNodeCarrier.Incoming>) -> T,
    ): T = coroutineScope {
        val incoming = channel.messages.map { message ->
            check(message.eventType == EVENT_TYPE)
            val item = carrier.receive(message.contentJson)
            if (item == MatrixNodeCarrier.Incoming.Closed || item == MatrixNodeCarrier.Incoming.Invalid) {
                disconnected.complete(Unit)
            }
            item
        }.onCompletion { disconnected.complete(Unit) }.produceIn(this)
        try {
            block(incoming)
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

    private suspend fun challenge(
        incoming: ReceiveChannel<MatrixNodeCarrier.Incoming>,
        checkForeground: (() -> Unit)?,
        open: () -> String,
    ): JsonObject {
        channel.awaitReady()
        checkTarget()
        checkForeground?.invoke()
        check(channel.isActive)
        channel.send(EVENT_TYPE, open()).getOrThrow()
        val event = next(incoming)
        check(event.string("type") == "event" && event.string("event") == "connect.challenge")
        checkTarget()
        checkForeground?.invoke()
        check(channel.isActive)
        return event.getValue("payload") as JsonObject
    }

    /** Preview creates neither a device identity nor an application. Every signed action uses a fresh link. */
    internal suspend fun inspectInvitation(id: String): PersonalOffer = withTransport { incoming ->
        withTimeout(20_000L) {
            val challenge = challenge(incoming, null) { carrier.openEnrollment(id, "apply") }
            PersonalOffer.read(challenge, id, "apply")
        }
    }

    internal suspend fun applyForAccess(offer: PersonalOffer): PersonalReceipt =
        submitEnrollment(offer.invitation, offer)

    internal suspend fun checkApplication(id: String): PersonalReceipt = submitEnrollment(id, null)

    private suspend fun submitEnrollment(id: String, reviewed: PersonalOffer?): PersonalReceipt = withTransport { incoming ->
        withTimeout(20_000L) {
            val status = reviewed == null
            val operation = if (status) "status" else "apply"
            val challenge = challenge(incoming, null) { carrier.openEnrollment(id, operation) }
            val offer = PersonalOffer.read(challenge, id, operation)
            if (!status) check(offer == reviewed)
            val proof = enrollmentProof(challenge, offer.scopes)
            val receipt = call("connect", proof, incoming) as JsonObject
            PersonalReceipt.read(receipt, offer, status, checkNotNull((proof.getValue("device") as JsonObject).string("id")))
        }
    }

    /** A lost response can be collected again only until the first successful login. */
    internal suspend fun collectSetup(id: String, approved: PersonalReceipt): String? {
        check(approved.outcome == EnrollmentOutcome.Approved)
        if (hasEnrollment(approved)) return null
        return withTransport { incoming ->
            withTimeout(20_000L) {
                val challenge = challenge(incoming, null) { carrier.openEnrollment(id, "activate") }
                val offer = PersonalOffer.read(challenge, id, "activate")
                check(offer.scopes == approved.granted)
                val proof = enrollmentProof(challenge, offer.scopes)
                check((proof.getValue("device") as JsonObject).string("id") == approved.fingerprint)
                val response = call("connect", proof, incoming) as JsonObject
                val setup = response.toString()
                val parsed = readSetup(setup, approved.fingerprint, recovery = false, now = challenge.timestamp())
                check(parsed.scopes == approved.granted)
                setup
            }
        }
    }

    private suspend fun hasEnrollment(approved: PersonalReceipt): Boolean {
        checkTarget()
        val local = identity.loadOrCreate().getOrThrow()
        check(local.deviceId == approved.fingerprint)
        val slot = OpenClawDeviceTokenSlot(target.device.value, local.deviceId, "operator")
        val saved = credentials.loadEntry(slot).getOrThrow() ?: return false
        check(saved.role == "operator" && saved.scopes.sorted() == approved.granted)
        return true
    }

    internal suspend fun loginAfterApproval(approved: PersonalReceipt, setup: String?) {
        check(approved.outcome == EnrollmentOutcome.Approved)
        useLink(setup, false, null, action = { session ->
            check(session.operatorId == approved.fingerprint)
            if (setup == null) check(session.methods.isNotEmpty())
        }, expectedLogin = approved.approvedLogin())
    }

    /** Reconnect only with an existing personal credential. Do not retry activation or create keys. */
    internal suspend fun savedChatAccess(expected: PersonalLogin? = null): ChatAccess {
        checkTarget()
        val local = checkNotNull(identity.loadExisting().getOrThrow())
        val slot = OpenClawDeviceTokenSlot(target.device.value, local.deviceId, "operator")
        val saved = checkNotNull(credentials.loadEntry(slot).getOrThrow())
        val scopes = saved.scopes.sorted()
        check(saved.role == "operator" && saved.token.isNotBlank())
        check("operator.read" in scopes && scopes.distinct() == scopes && PERSONAL_SCOPES.containsAll(scopes))
        val login = PersonalLogin(local.deviceId, scopes)
        check(expected == null || expected == login)
        return ChatAccess(target, login, personalAgent(login))
    }

    /** A role with multiple agents cannot disambiguate this personal chat. */
    internal suspend fun personalAgent(login: PersonalLogin): String =
        useLink(null, false, null, expectedLogin = login) { session ->
            check(session.operatorId == login.fingerprint && "agents.list" in session.methods)
            val listing = session.request("agents.list", buildJsonObject {}) as JsonObject
            val agent = (listing.getValue("agents") as JsonArray).single() as JsonObject
            val id = checkNotNull(agent.string("id"))
            check(isPersonalAgentId(id))
            checkTarget()
            id
        }

    private suspend fun <T> useLink(
        bootstrap: String?,
        recoverPairing: Boolean,
        checkForeground: (() -> Unit)?,
        expectedLogin: PersonalLogin? = null,
        action: suspend (AssistantOperatorSession) -> T,
    ): T = withTransport { incoming ->
        coroutineScope {
            val session = withTimeout(20_000L) {
                val challenge = challenge(incoming, checkForeground) { carrier.open() }
                check("enrollment" !in challenge)
                check(challenge["matrixOperatorV1"] == JsonPrimitive(true))
                supportsResponseParts = challenge["matrixOperatorResponsePartsV1"] == JsonPrimitive(true)
                authenticate(challenge, bootstrap, recoverPairing, incoming, checkForeground, expectedLogin)
            }
            val lease = launch {
                var sequence = 0L
                while (true) {
                    delay(10_000L)
                    checkTarget()
                    checkForeground?.invoke()
                    channel.send(EVENT_TYPE, carrier.heartbeat(sequence++)).getOrThrow()
                }
            }
            try {
                action(session)
            } finally {
                lease.cancel()
            }
        }
    }

    private class Setup(val token: String, val scopes: List<String>)

    // Accept the existing Gateway CLI output. Only its token and the signed scope request go on the wire.
    private fun readSetup(input: String, deviceId: String, recovery: Boolean, now: Long): Setup {
        try {
            require(input.length in 1..2048)
            val value = input.trim()
            if (SETUP_TOKEN.matches(value)) {
                return Setup(value, if (recovery) RECOVERY_SCOPES.sorted() else INITIAL_SCOPES)
            }
            val fields = Json.parseToJsonElement(value) as JsonObject
            require(fields.keys == setOf("operatorId", "bootstrapToken", "expiresAtMs", "scopes"))
            require(fields.string("operatorId") == deviceId)
            val expiry = fields.getValue("expiresAtMs") as JsonPrimitive
            require(!expiry.isString && requireNotNull(expiry.longOrNull) > now)
            val token = requireNotNull(fields.string("bootstrapToken"))
            require(SETUP_TOKEN.matches(token))
            val scopes = fields.strings("scopes")
            require("operator.read" in scopes && ("operator.pairing" in scopes) == recovery)
            require(scopes.distinct().size == scopes.size && (if (recovery) RECOVERY_SCOPES else PERSONAL_SCOPES).containsAll(scopes))
            return Setup(token, scopes.sorted())
        } catch (_: Exception) {
            // Parser errors can contain the setup secret.
            throw OperatorBootstrapInvalid()
        }
    }

    /** Proof for a verified pending invitation. Never reads the paired session or sends a credential. */
    internal suspend fun enrollmentProof(challenge: JsonObject, scopes: List<String>): JsonObject {
        val requested = scopes.toList()
        require("operator.read" in requested && requested.distinct() == requested && requested.all { it in PERSONAL_SCOPES })
        val timestamp = challenge.timestamp()
        require(timestamp > 0 && challenge.string("nonce")?.matches(ENROLLMENT_NONCE) == true)
        checkTarget()
        val local = identity.loadOrCreate().getOrThrow()
        val params = signedConnect(local, challenge, requested, timestamp, token = null, bootstrap = false)
        checkTarget()
        return params
    }

    private fun JsonObject.timestamp(): Long =
        (this["ts"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: error("Invalid challenge")

    private suspend fun signedConnect(
        local: OpenClawDeviceIdentity,
        challenge: JsonObject,
        requested: List<String>,
        timestamp: Long,
        token: String?,
        bootstrap: Boolean,
        management: Boolean = false,
    ): JsonObject {
        val nonce = requireNotNull(challenge.string("nonce")).also { require(it.isNotBlank()) }
        require(!nonce.startsWith("management:"))
        return operatorProof(
            local, nonce, timestamp, requested, appVersion, supportsResponseParts, token, bootstrap, management,
            personalRequest = challenge["matrixOperatorPersonalPairing"] == JsonPrimitive(true),
        ) {
            identity.signV3(it).getOrThrow()
        }
    }

    private suspend fun authenticate(
        challenge: JsonObject,
        bootstrap: String?,
        recoverPairing: Boolean,
        incoming: ReceiveChannel<MatrixNodeCarrier.Incoming>,
        checkForeground: (() -> Unit)?,
        expectedLogin: PersonalLogin?,
    ): AssistantOperatorSession {
        val management = checkForeground != null
        val local = if (management || expectedLogin != null) {
            checkNotNull(identity.loadExisting().getOrThrow())
        } else {
            identity.loadOrCreate().getOrThrow()
        }
        // The separate signing identity is scoped to the complete account/room/peer-device tuple.
        val slot = OpenClawDeviceTokenSlot(target.device.value, local.deviceId, "operator")
        val saved = credentials.loadEntry(slot).getOrThrow()
        val timestamp = challenge.timestamp()
        require(!recoverPairing || bootstrap != null)
        val setup = bootstrap?.let { readSetup(it, local.deviceId, recoverPairing, timestamp) }
        expectedLogin?.let {
            check(local.deviceId == it.fingerprint && !recoverPairing && checkForeground == null)
            if (setup != null) {
                check(saved == null && setup.scopes == it.granted)
            } else {
                check(saved?.role == "operator" && saved.scopes.sorted() == it.granted)
            }
        }
        val token = requireNotNull(setup?.token ?: saved?.token) { "Operator pairing required" }
        val requested = if (management) {
            require(setup == null && !recoverPairing && "operator.pairing" in requireNotNull(saved).scopes)
            listOf("operator.pairing")
        } else {
            setup?.scopes ?: requireNotNull(saved).scopes
        }
        val supported = if ("operator.pairing" in requested) RECOVERY_SCOPES else PERSONAL_SCOPES
        require(requested.isNotEmpty() && supported.containsAll(requested))
        require(PERSONAL_PAIRING !in requested || "operator.read" in requested)
        val params = signedConnect(local, challenge, requested, timestamp, token, bootstrap = bootstrap != null, management = management)
        val hello = call("connect", params, incoming, checkForeground) as JsonObject
        check(hello.string("type") == "hello-ok" && hello["protocol"] == JsonPrimitive(4))
        val auth = hello.getValue("auth") as JsonObject
        if (bootstrap != null) check(auth.string("method") == "bootstrap-token")
        val granted = auth.strings("scopes")
        check(auth.string("role") == "operator" && requested.containsAll(granted) && granted.isNotEmpty())
        if (expectedLogin != null) {
            check(granted.sorted() == expectedLogin.granted)
            if (bootstrap == null) check(auth.string("method") == "device-token")
        }
        val features = hello.getValue("features") as JsonObject
        val advertised = features.strings("methods").toSet()
        val personalRequest = (features["capabilities"] as? JsonArray)?.contains(JsonPrimitive(PERSONAL_REQUEST)) == true
        if (personalRequest) {
            check((params["caps"] as JsonArray).contains(JsonPrimitive(PERSONAL_REQUEST)))
            check(auth.string("method") == "device-token" && "operator.read" in granted && PERSONAL_SCOPES.containsAll(granted))
        }
        supportsResponseParts =
            supportsResponseParts && (features["capabilities"] as? JsonArray)?.contains(JsonPrimitive("matrix.operator.responseParts.v1")) == true
        if (bootstrap != null) check(advertised.isEmpty() && granted.toSet() == requested.toSet())
        checkTarget()
        val returned = auth.string("deviceToken") ?: if (bootstrap == null) token else error("Missing operator grant")
        if (management) {
            check(features.getValue("capabilities") == JsonArray(listOf(JsonPrimitive("operator.management"))))
            check(auth.keys == setOf("method", "role", "scopes"))
            check(auth.string("method") == "device-token" && granted == requested && "deviceToken" !in auth)
            check(advertised.containsAll(CONFIRMATION_METHODS) && advertised.all { it in CONFIRMATION_METHODS || it in MANAGEMENT_ACTIONS })
        } else {
            // The current role can narrow this session without replacing the device credential.
            // Keep its original request for the next login. Only granted scopes apply below.
            val credentialScopes = if (bootstrap == null && returned == token) requested else granted
            val write = credentials.saveToken(slot, returned, credentialScopes, saved?.token)
            // The one-use setup was consumed. Retry only the local first write, never the network operation.
            if (bootstrap != null && expectedLogin != null && write.exceptionOrNull() is IOException) {
                currentCoroutineContext().ensureActive()
                checkTarget()
                check(channel.isActive && identity.loadExisting().getOrThrow()?.deviceId == local.deviceId)
                check(credentials.saveToken(slot, returned, granted).getOrThrow())
            } else {
                check(write.getOrThrow())
            }
        }
        return object : AssistantOperatorSession {
            private val writer = Mutex()
            override val channelAccountId = challenge.string("matrixOperatorAccountId")
            override val operatorId = local.deviceId
            override val gatewayVersion = (hello["server"] as? JsonObject)?.string("version")
            override val controlUiUrl = if (management) hello.string("controlUiUrl")?.let(::trustedDashboard) else null
            override val personalNodeSetup = !management && bootstrap == null &&
                PERSONAL_PAIRING in granted && "operator.pairing" !in granted && "operator.read" in granted
            override val pairingRequestScope = when {
                management || bootstrap != null || "operator.pairing" in granted || PERSONAL_PAIRING in granted -> null
                !advertised.containsAll(listOf("device.scopes.requestUpgrade", "device.scopes.waitUpgrade")) -> null
                personalRequest -> PERSONAL_PAIRING
                else -> "operator.pairing"
            }
            override suspend fun requestPairingAccess() = writer.withLock {
                val desired = (granted + checkNotNull(pairingRequestScope)).sorted()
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
                check(scopes.sorted() == desired)
                checkTarget()
                val nextToken = requireNotNull(outcome.string("deviceToken")).also { require(it.isNotBlank()) }
                check(nextToken != returned && channel.isActive && identity.loadExisting().getOrThrow()?.deviceId == local.deviceId)
                check(credentials.saveToken(slot, nextToken, scopes, returned).getOrThrow())
            }
            override val methods = if (management) advertised else advertised.filterTo(mutableSetOf()) { method ->
                val required = METHOD_SCOPES[method]
                required in granted || required == PERSONAL_PAIRING && "operator.pairing" in granted
            }
            override suspend fun request(method: String, parameters: JsonObject): JsonElement = writer.withLock {
                require(method in methods)
                // Acknowledgements for config writes can wait for gateway reload. The
                // enclosing session deadline and foreground checks still apply.
                val reload = when (method) {
                    PERSONAL_AGENT, UPDATE_INVENTORY -> true
                    MANAGEMENT_ROLE -> parameters["operation"] == JsonPrimitive("createReadRole")
                    in REVIEWED_CONFIG_WRITES -> parameters["operation"] == JsonPrimitive("apply")
                    else -> false
                }
                val timeout = if (reload) 90_000L else 15_000L
                withTimeout(timeout) { call(method, parameters, incoming, checkForeground) }
            }
        }
    }

    private suspend fun call(
        method: String,
        params: JsonObject,
        incoming: ReceiveChannel<MatrixNodeCarrier.Incoming>,
        checkForeground: (() -> Unit)? = null,
    ): JsonElement {
        val id = UUID.randomUUID().toString()
        val request = buildJsonObject {
            put("type", "req")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        checkTarget()
        check(channel.isActive)
        checkForeground?.invoke()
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
            checkForeground?.invoke()
            if (response["ok"] == JsonPrimitive(false)) {
                val error = response["error"] as? JsonObject
                if (method == "connect") {
                    if ((error?.get("details") as? JsonObject)?.string("code") == "AUTH_BOOTSTRAP_TOKEN_INVALID") throw OperatorBootstrapInvalid()
                    if (error?.string("code") == "FORBIDDEN") throw OperatorSignInDenied()
                    if (error?.string("code") == "NOT_PAIRED") throw OperatorConfirmationRequired()
                }
                if ((method == "users.management.begin" || method == "users.management.confirm") && error?.string("code") == "FORBIDDEN") {
                    throw ManagementStartDenied()
                }
                if (method == NODE_STATUS && error?.string("code") == "FORBIDDEN") throw NodeStatusDenied()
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
        private val CONFIRMATION_METHODS = setOf("users.management.begin", "users.management.confirm", "users.management.close")
        private val REVIEWED_CONFIG_WRITES = setOf(MANAGEMENT_NODES, MANAGEMENT_SETTINGS, MANAGEMENT_SITES, MANAGEMENT_OFFERS, MANAGEMENT_MODEL, MANAGEMENT_AGENT_NAME, MANAGEMENT_AGENT_REMOVAL, MANAGEMENT_SUSPENSION)
        private val MANAGEMENT_ACTIONS = setOf(
            MANAGEMENT_DIRECTORY, MANAGEMENT_IMPACT, MANAGEMENT_ASSIGNMENT, MANAGEMENT_SUSPENSION, MANAGEMENT_RENAME, MANAGEMENT_MODEL, MANAGEMENT_AGENT_NAME, MANAGEMENT_AGENT_REMOVAL, MANAGEMENT_STATUS, MANAGEMENT_SETTINGS, MANAGEMENT_ROLE, MANAGEMENT_OFFERS, MANAGEMENT_SITES, MANAGEMENT_NODES,
            PERSONAL_AGENT, PERSONAL_DEVICES, MemberInvitation.OPTIONS, "users.enrollment.list", "users.enrollment.join",
            "users.enrollment.verify", MemberInvitation.INVITE, "users.enrollment.decide", "users.enrollment.revoke",
        )
        private val ENROLLMENT_NONCE = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val SETUP_TOKEN = Regex("[A-Za-z0-9_-]{1,256}")
        internal val INITIAL_SCOPES = listOf("operator.approvals", "operator.questions", "operator.read")
        internal const val PERSONAL_REQUEST = "operator.pairing.personal.request"
        internal const val PERSONAL_PAIRING = "operator.pairing.personal"
        internal val PERSONAL_SCOPES = INITIAL_SCOPES + PERSONAL_PAIRING
        private val RECOVERY_SCOPES = INITIAL_SCOPES + "operator.pairing"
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
            put(UPDATE_INVENTORY, PERSONAL_PAIRING)
            put(NODE_SETUP, PERSONAL_PAIRING)
            put("device.pair.rename", "operator.pairing")
            put("node.rename", "operator.pairing")
        }
    }
}

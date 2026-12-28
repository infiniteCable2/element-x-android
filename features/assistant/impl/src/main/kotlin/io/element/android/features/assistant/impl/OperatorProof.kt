/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.os.SystemClock
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentity
import io.element.android.features.androidtoolbox.api.OpenClawDeviceProof
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean

/** The same signed native connect shape is used for login, enrollment and explicit confirmation. */
internal suspend fun operatorProof(
    local: OpenClawDeviceIdentity,
    nonce: String,
    timestamp: Long,
    requested: List<String>,
    appVersion: String,
    supportsResponseParts: Boolean,
    token: String? = null,
    bootstrap: Boolean = false,
    management: Boolean = false,
    personalRequest: Boolean = false,
    sign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof,
): JsonObject {
    val claim = OpenClawDeviceAuthClaim(
        "openclaw-android",
        "ui",
        "operator",
        requested,
        timestamp,
        token,
        nonce,
        "android",
        "phone",
    )
    val proof = sign(claim)
    check(proof.id == local.deviceId && proof.publicKey == local.publicKey)
    check(proof.nonce == nonce && proof.signedAt == timestamp)
    return buildJsonObject {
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
            if (management) add(JsonPrimitive("operator.management"))
            if (personalRequest && !management && !bootstrap && token != null) {
                add(JsonPrimitive(MatrixOperatorConnection.PERSONAL_REQUEST))
            }
            if (supportsResponseParts) add(JsonPrimitive("matrix.operator.responseParts.v1"))
        }))
        put("scopes", JsonArray(requested.map(::JsonPrimitive)))
        if (token != null) {
            put("auth", buildJsonObject { put(if (bootstrap) "bootstrapToken" else "deviceToken", token) })
        }
        put("device", buildJsonObject {
            put("id", proof.id)
            put("publicKey", proof.publicKey)
            put("signature", proof.signature)
            put("signedAt", proof.signedAt)
            put("nonce", proof.nonce)
        })
    }
}

/** Bound to one foreground connection. Its owner closes this on lock, background or disconnect. */
internal class ManagementConfirmation(
    challenge: JsonObject,
    private val registered: OpenClawDeviceIdentity,
    personal: OpenClawDeviceIdentity,
    private val appVersion: String,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    forChange: Boolean = false,
    private val checkCurrent: suspend () -> Unit,
) {
    private val started = elapsed()
    private val consumed = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val nonce = (challenge["nonce"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    private val timestamp = (challenge["ts"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

    init {
        require(registered.deviceId != personal.deviceId && registered.publicKey != personal.publicKey)
        val prefix = if (forChange) "management:action:" else "management:"
        require(nonce.startsWith(prefix) && ("management:" + nonce.removePrefix(prefix)).matches(MANAGEMENT_NONCE))
        require(timestamp != null && timestamp > 0)
    }

    fun close() {
        closed.set(true)
    }

    private suspend fun checkLive() {
        checkCurrent()
        currentCoroutineContext().ensureActive()
        check(!closed.get() && elapsed() - started in 0L until 30_000L)
    }

    /** The caller supplies a dedicated, user-confirmed signer. No access to everyday credentials. */
    suspend fun confirm(confirmAndSign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof): JsonObject {
        check(consumed.compareAndSet(false, true))
        checkLive()
        val result = operatorProof(
            local = registered,
            nonce = nonce,
            timestamp = requireNotNull(timestamp),
            requested = listOf("operator.admin"),
            appVersion = appVersion,
            supportsResponseParts = false,
            sign = confirmAndSign,
        )
        checkLive()
        return result
    }

    private companion object {
        val MANAGEMENT_NONCE = Regex("management:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

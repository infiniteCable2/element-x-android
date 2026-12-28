/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl.identity

import com.google.crypto.tink.subtle.Ed25519Sign
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentity
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentityStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceProof
import io.element.android.libraries.core.coroutine.CoroutineDispatchers
import io.element.android.libraries.core.extensions.runCatchingExceptions
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.Base64

@ContributesBinding(AppScope::class)
class DefaultOpenClawDeviceIdentityStore(
    storage: AndroidNodeCredentialStorage,
    dispatchers: CoroutineDispatchers,
) : OpenClawDeviceIdentityStore by StoredDeviceIdentity(storage, dispatchers, IDENTITY_ENTRY)

internal class StoredDeviceIdentity(
    private val storage: AndroidNodeCredentialStorage,
    private val dispatchers: CoroutineDispatchers,
    private val entry: String,
) : OpenClawDeviceIdentityStore {
    override suspend fun loadExisting(): Result<OpenClawDeviceIdentity?> = withContext(dispatchers.io) {
        runCatchingExceptions { storage.read(entry)?.let { decode(it) { pair -> pair.publicIdentity() } } }
    }

    override suspend fun loadOrCreate(): Result<OpenClawDeviceIdentity> = withContext(dispatchers.io) {
        runCatchingExceptions { decode(loadOrCreateRecord()) { pair -> pair.publicIdentity() } }
    }

    override suspend fun signV3(claim: OpenClawDeviceAuthClaim): Result<OpenClawDeviceProof> = withContext(dispatchers.io) {
        runCatchingExceptions {
            decode(checkNotNull(storage.read(entry))) { pair ->
                val identity = pair.publicIdentity()
                val seed = pair.privateKey
                try {
                    val signature = Ed25519Sign(seed).sign(claim.payloadV3(identity.deviceId).toByteArray(Charsets.UTF_8))
                    OpenClawDeviceProof(identity.deviceId, identity.publicKey, signature.base64Url(), claim.signedAtMs, claim.nonce)
                } finally {
                    seed.fill(0)
                }
            }
        }
    }

    private suspend fun loadOrCreateRecord(): String {
        return checkNotNull(storage.update(entry) { existing ->
            existing ?: run {
                val seed = Ed25519Sign.KeyPair.newKeyPair().privateKey
                try {
                    buildJsonObject {
                        put("version", 1)
                        put("seed", Base64.getEncoder().encodeToString(seed))
                    }.toString()
                } finally {
                    seed.fill(0)
                }
            }
        })
    }

    private fun <T> decode(record: String, block: (Ed25519Sign.KeyPair) -> T): T {
        val seed = try {
            val objectValue = Json.parseToJsonElement(record) as JsonObject
            check(objectValue["version"] == JsonPrimitive(1))
            val encoded = (objectValue["seed"] as JsonPrimitive).takeIf { it.isString }?.content ?: error("Missing seed")
            Base64.getDecoder().decode(encoded).also { check(it.size == 32) }
        } catch (_: Exception) {
            // Parsing diagnostics can contain the private seed. Return only a fixed error.
            error("The stored OpenClaw identity is invalid; it was not replaced.")
        }
        try {
            return block(Ed25519Sign.KeyPair.newKeyPairFromSeed(seed))
        } finally {
            seed.fill(0)
        }
    }
}

internal const val IDENTITY_ENTRY = "identity.v1"
internal fun ByteArray.base64Url(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
private fun Ed25519Sign.KeyPair.publicIdentity(): OpenClawDeviceIdentity = publicKey.asDeviceIdentity()

internal fun ByteArray.asDeviceIdentity(): OpenClawDeviceIdentity {
    val id = MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    return OpenClawDeviceIdentity(id, base64Url())
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl.identity

import com.google.crypto.tink.subtle.Ed25519Sign
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import io.element.android.features.androidtoolbox.api.ManagementKeyPrompt
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentity
import io.element.android.features.androidtoolbox.api.OpenClawDeviceProof
import io.element.android.features.androidtoolbox.api.OpenClawManagementKeys
import io.element.android.libraries.core.coroutine.CoroutineDispatchers
import io.element.android.libraries.cryptography.api.EncryptionDecryptionService
import io.element.android.libraries.cryptography.api.SecretKeyRepository
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Base64

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class DefaultOpenClawManagementKeys(
    private val storage: AndroidNodeCredentialStorage,
    private val keys: SecretKeyRepository,
    private val crypto: EncryptionDecryptionService,
    private val dispatchers: CoroutineDispatchers,
) : OpenClawManagementKeys {
    private val promptLock = Mutex()

    private fun entry(operatorId: String): String {
        require(OPERATOR_ID.matches(operatorId))
        return "operator.confirmation.v1.$operatorId"
    }

    private fun decode(record: String): ByteArray = Base64.getDecoder().decode(record).also {
        check(it.size == PUBLIC_BYTES + IV_BYTES + SEED_BYTES + TAG_BYTES)
    }

    // Existing Base64 records occupy slot 0. A colon cannot occur in Base64.
    // Replace both pointers in one encrypted DataStore edit, never the active wrapper.
    private class Slots(val active: String, val second: Boolean = false, val pending: String? = null) {
        fun encode(): String = when {
            !second && pending == null -> active
            else -> listOfNotNull(if (second) "1" else "0", active, pending).joinToString(":")
        }

        fun alias(name: String, replacement: Boolean = false) = if (second != replacement) "$name.replacement" else name
    }

    private fun identity(record: String) = decode(record).copyOfRange(0, PUBLIC_BYTES).asDeviceIdentity()

    private fun slots(value: String): Slots {
        val fields = value.split(':', limit = 4)
        if (fields.size == 1) return Slots(value)
        check(fields.size in 2..3 && fields.first() in listOf("0", "1"))
        return Slots(fields[1], fields.first() == "1", fields.getOrNull(2))
    }

    override suspend fun publicIdentity(operatorId: String): OpenClawDeviceIdentity? =
        storage.read(entry(operatorId))?.let { identity(slots(it).active) }

    override suspend fun lastConfirmed(operatorId: String): String? =
        storage.read(entry(operatorId) + ".lastConfirmed")

    override suspend fun noteConfirmation(operatorId: String, fingerprint: String, accepted: Boolean) {
        promptLock.withLock {
            check(publicIdentity(operatorId)?.deviceId == fingerprint)
            storage.update(entry(operatorId) + ".lastConfirmed") { if (accepted) fingerprint else null }
        }
    }

    override suspend fun pendingIdentity(operatorId: String): OpenClawDeviceIdentity? =
        storage.read(entry(operatorId))?.let { slots(it).pending }?.let(::identity)

    private suspend fun generate(name: String, prompt: ManagementKeyPrompt): String {
        val key = keys.getOrCreatePerUseKey(name)
        val cipher = crypto.createEncryptionCipher(key)
        prompt.authorize(cipher, keys.allowsDeviceCredential(key))
        currentCoroutineContext().ensureActive()
        check(cipher.iv.size == IV_BYTES)
        val pair = Ed25519Sign.KeyPair.newKeyPair()
        val seed = pair.privateKey
        val public = pair.publicKey
        val sealed = try {
            cipher.updateAAD(name.toByteArray() + public)
            cipher.doFinal(seed)
        } finally {
            seed.fill(0)
        }
        check(sealed.size == SEED_BYTES + TAG_BYTES)
        return Base64.getEncoder().encodeToString(public + cipher.iv + sealed)
    }

    override suspend fun create(operatorId: String, prompt: ManagementKeyPrompt): OpenClawDeviceIdentity = withContext(dispatchers.io) {
        promptLock.withLock {
            val name = entry(operatorId)
            check(storage.read(name) == null) { "A confirmation key already exists." }
            val record = generate(name, prompt)
            storage.update(name) { previous ->
                check(previous == null)
                record
            }
            identity(record)
        }
    }

    override suspend fun prepareReplacement(
        operatorId: String,
        active: String,
        prompt: ManagementKeyPrompt,
    ): OpenClawDeviceIdentity = withContext(dispatchers.io) {
        promptLock.withLock {
            val name = entry(operatorId)
            val snapshot = checkNotNull(storage.read(name))
            val current = slots(snapshot)
            check(current.pending == null && identity(current.active).deviceId == active)
            val unused = current.alias(name, replacement = true)
            if (keys.hasKey(unused).first()) {
                keys.deleteKey(unused)
                check(!keys.hasKey(unused).first())
            }
            val replacement = generate(unused, prompt)
            val next = identity(replacement)
            check(next.deviceId != active && next.deviceId != operatorId)
            storage.update(name) {
                check(it == snapshot)
                Slots(current.active, current.second, replacement).encode()
            }
            next
        }
    }

    private suspend fun changeReplacement(
        operatorId: String,
        active: String,
        pending: String,
        change: suspend (Slots, String, String) -> Slots,
    ) {
        promptLock.withLock {
            val name = entry(operatorId)
            val snapshot = checkNotNull(storage.read(name))
            val current = slots(snapshot)
            val record = checkNotNull(current.pending)
            check(identity(current.active).deviceId == active && identity(record).deviceId == pending && active != pending)
            val result = change(current, record, snapshot)
            currentCoroutineContext().ensureActive()
            storage.update(name) {
                check(it == snapshot)
                result.encode()
            }
            // Only retire the unused wrapper after the new selection is durably stored.
            // If interrupted, the next preparation cleans that slot before reuse.
            withContext(dispatchers.io) {
                val retired = result.alias(name, replacement = true)
                if (keys.hasKey(retired).first()) keys.deleteKey(retired)
            }
        }
    }

    override suspend fun discardReplacement(operatorId: String, active: String, pending: String) =
        changeReplacement(operatorId, active, pending) { current, _, _ -> Slots(current.active, current.second) }

    override suspend fun activateReplacement(
        operatorId: String,
        active: String,
        pending: String,
        prompt: ManagementKeyPrompt,
        verify: suspend (OpenClawDeviceIdentity, suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof) -> Unit,
    ) = changeReplacement(operatorId, active, pending) { current, record, snapshot ->
        val alias = current.alias(entry(operatorId), replacement = true)
        val available = java.util.concurrent.atomic.AtomicBoolean(true)
        var signed = false
        try {
            verify(identity(record)) { claim ->
                check(available.compareAndSet(true, false))
                sign(operatorId, alias, record, snapshot, claim, prompt).also { signed = true }
            }
            check(signed)
            Slots(record, !current.second)
        } finally {
            available.set(false)
        }
    }

    override suspend fun confirm(
        operatorId: String,
        claim: OpenClawDeviceAuthClaim,
        prompt: ManagementKeyPrompt,
    ): OpenClawDeviceProof = promptLock.withLock {
        val name = entry(operatorId)
        val snapshot = checkNotNull(storage.read(name))
        val current = slots(snapshot)
        sign(operatorId, current.alias(name), current.active, snapshot, claim, prompt)
    }

    private suspend fun sign(
        operatorId: String,
        name: String,
        record: String,
        snapshot: String,
        claim: OpenClawDeviceAuthClaim,
        prompt: ManagementKeyPrompt,
    ): OpenClawDeviceProof = withContext(dispatchers.io) {
        require(claim.role == "operator" && claim.token == null)
        require(claim.clientId == "openclaw-android" && claim.clientMode == "ui" && claim.platform == "android" && claim.deviceFamily == "phone")
        require(claim.signedAtMs > 0 && NONCE.matches(claim.nonce))
        val bytes = decode(record)
        val public = bytes.copyOfRange(0, PUBLIC_BYTES)
        val local = public.asDeviceIdentity()
        check(local.deviceId != operatorId)
        // Validate and sign one immutable snapshot even if a caller holds a mutable scope list.
        val requested = claim.scopes.toList()
        require(requested == listOf("operator.admin"))
        val payload = OpenClawDeviceAuthClaim(
            claim.clientId, claim.clientMode, claim.role, requested, claim.signedAtMs,
            null, claim.nonce, claim.platform, claim.deviceFamily,
        ).payloadV3(local.deviceId).toByteArray()
        check(keys.hasKey(name).first()) { "Confirmation key unavailable. Recovery required." }
        val key = keys.getOrCreateKey(name, requiresUserAuthentication = true)
        val cipher = crypto.createDecryptionCipher(key, bytes.copyOfRange(PUBLIC_BYTES, PUBLIC_BYTES + IV_BYTES))
        prompt.authorize(cipher, keys.allowsDeviceCredential(key))
        check(storage.read(entry(operatorId)) == snapshot)
        currentCoroutineContext().ensureActive()
        cipher.updateAAD(name.toByteArray() + public)
        val seed = cipher.doFinal(bytes, PUBLIC_BYTES + IV_BYTES, SEED_BYTES + TAG_BYTES)
        try {
            check(Ed25519Sign.KeyPair.newKeyPairFromSeed(seed).publicKey.contentEquals(public))
            val signature = Ed25519Sign(seed).sign(payload)
            OpenClawDeviceProof(local.deviceId, local.publicKey, signature.base64Url(), claim.signedAtMs, claim.nonce)
        } finally {
            seed.fill(0)
        }
    }

    private companion object {
        const val PUBLIC_BYTES = 32
        const val IV_BYTES = 12
        const val SEED_BYTES = 32
        const val TAG_BYTES = 16
        val OPERATOR_ID = Regex("[0-9a-f]{64}")
        val NONCE = Regex("management:(?:action:)?[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

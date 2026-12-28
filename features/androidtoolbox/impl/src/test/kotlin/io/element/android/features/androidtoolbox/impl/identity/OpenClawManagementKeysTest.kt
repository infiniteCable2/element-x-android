/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl.identity

import com.google.common.truth.Truth.assertThat
import com.google.crypto.tink.subtle.Ed25519Verify
import io.element.android.features.androidtoolbox.api.ManagementKeyPrompt
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.libraries.cryptography.api.SecretKeyRepository
import io.element.android.libraries.cryptography.impl.AESEncryptionDecryptionService
import io.element.android.tests.testutils.testCoroutineDispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import javax.crypto.SecretKey

class OpenClawManagementKeysTest {
    @get:Rule val folder = TemporaryFolder()
    private val personal = "a".repeat(64)
    private val other = "b".repeat(64)
    private val nonce = "management:90f34501-6daf-4ea6-81b8-703fa99ed302"
    private val allow = ManagementKeyPrompt { _, _ -> }
    private val deny = ManagementKeyPrompt { _, _ -> throw CancellationException("Test cancelled") }

    @Test
    fun confirmationHintIsBoundToOneOperatorAndActiveKeyAcrossRestarts() = runTest {
        val file = File(folder.root, "navigation.preferences_pb")
        val first = CredentialTestEnvironment(this, file)
        val store = keys(first)
        val id = store.create(personal, allow).deviceId
        assertThat(store.lastConfirmed(personal)).isNull()
        store.noteConfirmation(personal, id, true)
        first.close()
        val second = CredentialTestEnvironment(this, file, first.keys)
        try {
            val current = keys(second)
            assertThat(current.lastConfirmed(personal)).isEqualTo(id)
            assertThat(current.lastConfirmed(other)).isNull()
            val replacement = current.prepareReplacement(personal, id, allow).deviceId
            assertThat(runCatching { current.noteConfirmation(personal, replacement, true) }.isFailure).isTrue()
            assertThat(current.lastConfirmed(personal)).isEqualTo(id)
            current.activateReplacement(personal, id, replacement, allow) { _, sign -> sign(claim()) }
            assertThat(current.lastConfirmed(personal)).isNotEqualTo(replacement)
            current.noteConfirmation(personal, replacement, true)
            assertThat(runCatching { current.noteConfirmation(personal, id, false) }.isFailure).isTrue()
            assertThat(current.lastConfirmed(personal)).isEqualTo(replacement)
            current.noteConfirmation(personal, replacement, false)
            assertThat(current.lastConfirmed(personal)).isNull()
            assertThat(current.publicIdentity(personal)?.deviceId).isEqualTo(replacement)
        } finally {
            second.close()
        }
    }

    private fun claim(challenge: String = nonce, token: String? = null, scopes: List<String> = listOf("operator.admin")) =
        OpenClawDeviceAuthClaim("openclaw-android", "ui", "operator", scopes, 10, token, challenge, "android", "phone")

    private fun TestScope.keys(env: CredentialTestEnvironment) = DefaultOpenClawManagementKeys(
        env.storage,
        object : SecretKeyRepository by env.keys {
            override suspend fun getOrCreateKey(alias: String, requiresUserAuthentication: Boolean): SecretKey {
                check(requiresUserAuthentication)
                return env.keys.getOrCreateKey(alias, true)
            }
        },
        AESEncryptionDecryptionService(),
        testCoroutineDispatchers(),
    )

    @Test
    fun `restored management identity signs only the exact approved native challenge after prompting`() = runTest {
        val file = File(folder.root, "operator.preferences_pb")
        val first = CredentialTestEnvironment(this, file)
        val store = keys(first)
        assertThat(store.publicIdentity(personal)).isNull()
        val registered = store.create(personal, allow)
        assertThat(registered).isNotEqualTo(first.identities.loadOrCreate().getOrThrow())
        first.close()
        val next = CredentialTestEnvironment(this, file, first.keys)
        try {
            val current = keys(next)
            assertThat(current.publicIdentity(personal)).isEqualTo(registered)
            var prompts = 0
            val prompt = ManagementKeyPrompt { _, _ -> prompts++ }
            for (bad in listOf(claim("login"), claim(token = "fixture"), claim(scopes = listOf("operator.read")))) {
                assertThat(runCatching { current.confirm(personal, bad, prompt) }.isFailure).isTrue()
            }
            assertThat(runCatching { current.confirm(other, claim(), prompt) }.isFailure).isTrue()
            assertThat(prompts).isEqualTo(0)
            val proof = current.confirm(personal, claim(), prompt)
            assertThat(proof.id).isEqualTo(registered.deviceId)
            val decode = Base64.getUrlDecoder()
            Ed25519Verify(decode.decode(registered.publicKey)).verify(decode.decode(proof.signature), claim().payloadV3(registered.deviceId).toByteArray())
            assertThat(prompts).isEqualTo(1)
            val change = claim(nonce.replace("management:", "management:action:"))
            val signedChange = current.confirm(personal, change, prompt)
            Ed25519Verify(decode.decode(registered.publicKey)).verify(
                decode.decode(signedChange.signature), change.payloadV3(registered.deviceId).toByteArray(),
            )
            assertThat(prompts).isEqualTo(2)
            assertThat(runCatching { current.confirm(personal, claim(), deny) }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
            assertThat(current.publicIdentity(personal)).isEqualTo(registered)
        } finally {
            next.close()
        }
    }

    @Test
    fun `cancellation and storage failure never publish a key and concurrent setup cannot replace an existing one`() = runTest {
        val env = CredentialTestEnvironment(this, File(folder.root, "setup.preferences_pb"))
        try {
            val store = keys(env)
            assertThat(runCatching { store.create(personal, deny) }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
            assertThat(store.publicIdentity(personal)).isNull()
            env.disk.failNextWrite = true
            assertThat(runCatching { store.create(personal, allow) }.isFailure).isTrue()
            assertThat(store.publicIdentity(personal)).isNull()
            val attempts = List(3) { async { runCatching { store.create(personal, allow) } } }.awaitAll()
            val registered = attempts.single { it.isSuccess }.getOrThrow()
            assertThat(store.publicIdentity(personal)).isEqualTo(registered)
            env.keys.deleteKey("operator.confirmation.v1.$personal")
            assertThat(runCatching { store.confirm(personal, claim(), allow) }.isFailure).isTrue()
            assertThat(runCatching { store.create(personal, allow) }.isFailure).isTrue()
            assertThat(store.publicIdentity(personal)).isEqualTo(registered)
        } finally {
            env.close()
        }
    }

    @Test
    fun lostWrapperReplacementSurvivesRestartAndRequiresSuccessfulLogin() = runTest {
        val file = File(folder.root, "lost.preferences_pb")
        val env = CredentialTestEnvironment(this, file)
        val store = keys(env)
        val active = store.create(personal, allow).deviceId
        env.keys.deleteKey("operator.confirmation.v1.$personal")
        val pending = store.prepareReplacement(personal, active, allow)
        env.close()
        val second = CredentialTestEnvironment(this, file, env.keys)
        try {
            val restored = keys(second)
            assertThat(restored.pendingIdentity(personal)).isEqualTo(pending)
            assertThat(restored.pendingIdentity(other)).isNull()
            assertThat(runCatching { restored.confirm(personal, claim(), allow) }.isFailure).isTrue()
            assertThat(runCatching { restored.prepareReplacement(personal, active, allow) }.isFailure).isTrue()
            val noProof = runCatching { restored.activateReplacement(personal, active, pending.deviceId, allow) { _, _ -> } }
            assertThat(noProof.isFailure).isTrue()
            var signed = false
            val denied = runCatching {
                restored.activateReplacement(personal, active, pending.deviceId, allow) { candidate, sign ->
                    assertThat(candidate).isEqualTo(pending)
                    signed = sign(claim()).id == pending.deviceId
                    error("Not registered")
                }
            }
            assertThat(signed).isTrue()
            assertThat(denied.isFailure).isTrue()
            assertThat(restored.publicIdentity(personal)?.deviceId).isEqualTo(active)
            restored.activateReplacement(personal, active, pending.deviceId, allow) { _, sign ->
                assertThat(sign(claim()).id).isEqualTo(pending.deviceId)
                assertThat(runCatching { sign(claim()) }.isFailure).isTrue()
            }
            assertThat(restored.confirm(personal, claim(), allow).id).isEqualTo(pending.deviceId)
            assertThat(restored.pendingIdentity(personal)).isNull()
            val another = restored.prepareReplacement(personal, pending.deviceId, allow)
            restored.activateReplacement(personal, pending.deviceId, another.deviceId, allow) { _, sign -> sign(claim()) }
            assertThat(restored.confirm(personal, claim(), allow).id).isEqualTo(another.deviceId)
            assertThat(second.keys.hasKey("operator.confirmation.v1.$personal.replacement").first()).isFalse()
        } finally {
            second.close()
        }
    }

    @Test
    fun cancellationAfterProofAndConcurrentChoicesCannotPromoteAStaleKey() = runTest {
        val env = CredentialTestEnvironment(this, File(folder.root, "lost-reply.preferences_pb"))
        try {
            val store = keys(env)
            val active = store.create(personal, allow).deviceId
            val pending = store.prepareReplacement(personal, active, allow).deviceId
            var prompted = false
            val interrupted = async {
                store.activateReplacement(personal, active, pending, allow) { _, sign ->
                    sign(claim())
                    prompted = true
                    throw CancellationException("Test lost foreground")
                }
            }
            interrupted.join()
            assertThat(interrupted.isCancelled).isTrue()
            assertThat(prompted).isTrue()
            assertThat(store.confirm(personal, claim(), allow).id).isEqualTo(active)
            val decisions = List(2) { index ->
                async {
                    runCatching {
                        if (index == 0) store.discardReplacement(personal, active, pending)
                        else store.activateReplacement(personal, active, pending, allow) { _, sign -> sign(claim()) }
                    }
                }
            }.awaitAll()
            val expected = if (decisions.first().isSuccess) active else pending
            assertThat(decisions.count { it.isSuccess }).isEqualTo(1)
            assertThat(store.confirm(personal, claim(), allow).id).isEqualTo(expected)
            assertThat(store.pendingIdentity(personal)).isNull()
        } finally {
            env.close()
        }
    }

    @Test
    fun cancellationStaleApprovalAndWriteFailureKeepTheOriginalLogin() = runTest {
        val env = CredentialTestEnvironment(this, File(folder.root, "rollback.preferences_pb"))
        try {
            val store = keys(env)
            val active = store.create(personal, allow).deviceId
            assertThat(runCatching { store.prepareReplacement(personal, active, deny) }.isFailure).isTrue()
            assertThat(store.pendingIdentity(personal)).isNull()
            val dropped = store.prepareReplacement(personal, active, allow).deviceId
            store.discardReplacement(personal, active, dropped)
            val spare = "operator.confirmation.v1.$personal.replacement"
            assertThat(env.keys.hasKey(spare).first()).isFalse()
            val next = store.prepareReplacement(personal, active, allow).deviceId
            assertThat(next).isNotEqualTo(dropped)
            assertThat(runCatching { store.discardReplacement(personal, active, dropped) }.isFailure).isTrue()
            suspend fun activate(id: String, prompt: ManagementKeyPrompt) = runCatching {
                store.activateReplacement(personal, active, id, prompt) { _, sign -> sign(claim()) }
            }
            assertThat(activate(dropped, allow).isFailure).isTrue()
            assertThat(activate(next, deny).exceptionOrNull()).isInstanceOf(CancellationException::class.java)
            env.disk.failNextWrite = true
            assertThat(activate(next, allow).isFailure).isTrue()
            assertThat(store.confirm(personal, claim(), allow).id).isEqualTo(active)
            assertThat(store.pendingIdentity(personal)?.deviceId).isEqualTo(next)
            assertThat(env.keys.hasKey(spare).first()).isTrue()
            store.discardReplacement(personal, active, next)
            assertThat(store.confirm(personal, claim(), allow).id).isEqualTo(active)
        } finally {
            env.close()
        }
    }
}

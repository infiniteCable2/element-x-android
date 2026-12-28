/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.api

import javax.crypto.Cipher

/** Authorize this exact operation with Android's CryptoObject. Cancellation aborts the operation. */
fun interface ManagementKeyPrompt {
    suspend fun authorize(cipher: Cipher, allowDeviceCredential: Boolean)
}

/** A separate key per personal operator. Reading and signing never provision a replacement. */
interface OpenClawManagementKeys {
    suspend fun publicIdentity(operatorId: String): OpenClawDeviceIdentity?
    /** Local navigation hint only. Never substitutes for a signed session. */
    suspend fun lastConfirmed(operatorId: String): String?
    suspend fun noteConfirmation(operatorId: String, fingerprint: String, accepted: Boolean)
    suspend fun pendingIdentity(operatorId: String): OpenClawDeviceIdentity?
    suspend fun prepareReplacement(operatorId: String, active: String, prompt: ManagementKeyPrompt): OpenClawDeviceIdentity
    suspend fun discardReplacement(operatorId: String, active: String, pending: String)

    /** The verifier must complete a fresh gateway login using the provided one-shot signer. */
    suspend fun activateReplacement(
        operatorId: String,
        active: String,
        pending: String,
        prompt: ManagementKeyPrompt,
        verify: suspend (OpenClawDeviceIdentity, suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof) -> Unit,
    )

    suspend fun create(operatorId: String, prompt: ManagementKeyPrompt): OpenClawDeviceIdentity
    suspend fun confirm(operatorId: String, claim: OpenClawDeviceAuthClaim, prompt: ManagementKeyPrompt): OpenClawDeviceProof
}

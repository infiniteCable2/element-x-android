/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.assistant.impl

import android.os.Build
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.activity.compose.LocalActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

private const val KEYSTORE = "AndroidKeyStore"

private fun alias(user: String, device: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest("$user\u0000$device".encodeToByteArray())
    return "matrix.management." + digest.joinToString("") { "%02x".format(it) }
}

private fun store() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

internal fun encodePoint(key: ECPublicKey): String {
    require(key.params.curve.field.fieldSize == 256)
    return "04" + key.w.affineX.toString(16).padStart(64, '0') + key.w.affineY.toString(16).padStart(64, '0')
}

private object DeviceKeys {
    @Synchronized
    fun prepare(account: String, device: String): String {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        val name = alias(account, device)
        val keyStore = store()
        if (!keyStore.containsAlias(name)) {
            val spec = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply {
                initialize(spec)
                generateKeyPair()
            }
        }
        return encodePoint(keyStore.getCertificate(name).publicKey as ECPublicKey)
    }

    fun signer(operation: MatrixOperation): Signature {
        val key = store().getKey(alias(operation.user, operation.device), null) as PrivateKey
        return Signature.getInstance("SHA256withECDSA").apply { initSign(key) }
    }
}

@Composable
internal fun MatrixKeyPreparation(account: SessionId, source: MatrixAccounts, binding: MatrixBinding) {
    var point by remember(account, source, binding) { mutableStateOf<String?>(null) }
    var failed by remember(account, source, binding) { mutableStateOf(false) }
    var preparing by remember(binding) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    TextButton(enabled = !preparing, onClick = {
        preparing = true
        scope.launch {
            failed = false
            try {
                point = null
                check(binding.user == account.value && source.binding(account) == binding)
                val prepared = withContext(Dispatchers.IO) { DeviceKeys.prepare(binding.user, binding.device) }
                check(source.binding(account) == binding)
                point = prepared
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                preparing = false
            }
        }
    }) { Text(stringResource(R.string.screen_matrix_key_prepare)) }
    point?.let { ManagementField(R.string.screen_matrix_key_public, it) }
    if (failed) Text(stringResource(R.string.screen_matrix_confirm_error))
}

private suspend fun FragmentActivity.signOperation(operation: MatrixOperation, title: String): String? {
    check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
    val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
    check(BiometricManager.from(this).canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS)
    val signature = withContext(Dispatchers.IO) { DeviceKeys.signer(operation) }
    val result = CompletableDeferred<Boolean>()
    val prompt = BiometricPrompt(this, object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(response: BiometricPrompt.AuthenticationResult) {
            result.complete(response.cryptoObject?.signature === signature)
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            result.complete(false)
        }
    })
    val subject = listOfNotNull(operation.subject, operation.targetDevice).joinToString(" · ")
    val info = BiometricPrompt.PromptInfo.Builder()
        .setAllowedAuthenticators(authenticators)
        .setTitle(title)
        .setSubtitle(subject)
        .build()
    fun active() = !isFinishing && !isDestroyed && lifecycle.currentState == Lifecycle.State.RESUMED
    if (!active()) return null
    return try {
        withTimeoutOrNull(operation.expires - SystemClock.elapsedRealtime()) {
            prompt.authenticate(info, BiometricPrompt.CryptoObject(signature))
            if (!result.await() || !active()) return@withTimeoutOrNull null
            val signed = withContext(Dispatchers.IO) {
                signature.update(operation.input(SystemClock.elapsedRealtime()))
                signatureValue(signature.sign())
            }
            signed.takeIf { active() && SystemClock.elapsedRealtime() < operation.expires }
        }
    } finally {
        if (!result.isCompleted) prompt.cancelAuthentication()
    }
}

internal typealias MatrixConfirmation = suspend (MatrixOperation, Int) -> String?

@Composable
internal fun rememberMatrixConfirmation(): MatrixConfirmation {
    val activity = LocalActivity.current as? FragmentActivity
    var error by remember(activity) { mutableStateOf(false) }
    if (error) {
        AlertDialog(
            onDismissRequest = { error = false },
            text = { Text(stringResource(R.string.screen_matrix_confirm_error)) },
            confirmButton = {
                TextButton(onClick = { error = false }) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }
    return remember(activity) {
        val confirm: MatrixConfirmation = { operation, title ->
            try {
                checkNotNull(activity).signOperation(operation, activity.getString(title))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = true
                null
            }
        }
        confirm
    }
}

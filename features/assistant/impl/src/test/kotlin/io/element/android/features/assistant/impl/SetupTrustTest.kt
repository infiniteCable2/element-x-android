// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class SetupTrustTest {
    private val address = "192.168.10.2:8443"
    private val manual = SetupEndpoint.parse(address, false)
    private val clock = 1767225601000L

    private fun certificate(index: Int) = checkNotNull(javaClass.getResourceAsStream("/node-setup/synthetic$index.pem")).use {
        CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
    }

    private fun qr(pin: String) = SetupEndpoint.parse("openclaw://pair/$address/${"00".repeat(16)}/$pin", true)

    @Test
    fun manualAttemptKeepsTheOriginalCertificateAndQrRequiresItsPinImmediately() {
        val trust = SetupTrust(manual) { clock }
        val original = certificate(0)
        val changed = certificate(1)
        trust.checkServerTrusted(arrayOf(original), "ECDSA")
        assertThat(trust.pin).isEqualTo(original.encoded.digestHex())
        val pinned = SetupTrust(qr(trust.pin)) { clock }
        for (verifier in listOf(trust, pinned)) {
            val result = runCatching { verifier.checkServerTrusted(arrayOf(changed), "ECDSA") }
            assertThat(result.exceptionOrNull()).isInstanceOf(CertificateException::class.java)
            verifier.checkServerTrusted(arrayOf(original), "ECDSA")
        }
    }

    @Test
    fun lifetimeCaHostAndChainCheckedBeforeAcceptingFirstPin() {
        val wrongAddress = SetupEndpoint.parse("192.168.10.3:8443", false)
        val trust = SetupTrust(manual) { clock }
        for ((verifier, chain) in listOf(
            SetupTrust(wrongAddress) { clock } to arrayOf(certificate(0)),
            SetupTrust(manual) { clock + 211000L } to arrayOf(certificate(0)),
            trust to arrayOf(certificate(0), certificate(1)),
            trust to arrayOf(certificate(2)),
            trust to arrayOf(certificate(3)),
        )) {
            val result = runCatching { verifier.checkServerTrusted(chain, "ECDSA") }
            assertThat(result.exceptionOrNull()).isInstanceOf(CertificateException::class.java)
            assertThat(runCatching { verifier.pin }.isFailure).isTrue()
        }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.appconfig

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.security.MessageDigest

class MatrixAccountPolicyTest {
    private val policy = MatrixAccountPolicy
    private val name = "matrix.example.org"
    private val origin = "https://$name:8448"
    private val hosts = object : HomeserverConnectionPolicy {
        override fun isAllowed(urlOrServerName: String) = true
    }

    private fun pin(url: String, server: String = name) = MessageDigest.getInstance("SHA-256")
        .digest("$url\n$server".toByteArray())
        .joinToString("") { "%02x".format(it) }

    @Test
    fun disabledByDefaultAndNoLabInRelease() {
        for (debug in listOf(true, false)) {
            assertThat(policy.selectDigest(debug, false, "")).isNull()
            assertThat(policy.selectDigest(debug, false, "invalid")).isNull()
            assertThat(policy.selectDigest(debug, true, pin(origin))).isNull()
        }
        assertThat(policy.selectDigest(false, true, "")).isNull()
        val lab = policy.selectDigest(true, true, "")
        assertThat(policy.resolve("https://127.0.0.1:48261", lab, hosts)).isEqualTo("127.0.0.1:48261")
        assertThat(policy.resolve(origin, null, hosts)).isNull()
    }

    @Test
    fun exactDestinationAndExistingHostLockAreBothRequired() {
        val configured = policy.selectDigest(false, false, pin(origin))
        assertThat(policy.resolve(origin, configured, hosts)).isEqualTo(name)
        assertThat(policy.resolve("$origin/", configured, hosts)).isEqualTo(name)
        val denied = object : HomeserverConnectionPolicy {
            override fun isAllowed(urlOrServerName: String) = false
        }
        assertThat(policy.resolve(origin, configured, denied)).isNull()
        listOf("https://$name", "https://$name:8449", "$origin/", "https://elsewhere.example.org:8448", "https://127.0.0.1:48261").forEach {
            assertThat(policy.resolve("$it/", configured, hosts)).isNull()
        }
    }

    @Test
    fun accountPortMustBeExplicitlyPartOfTheSamePair() {
        assertThat(policy.resolve(origin, pin(origin, "$name:8448"), hosts)).isEqualTo("$name:8448")
        assertThat(policy.resolve(origin, pin(origin, "$name:443"), hosts)).isNull()
        assertThat(policy.resolve(origin, pin(origin, "other.example.org"), hosts)).isNull()
        assertThat(policy.resolve("https://$name", pin("https://$name"), hosts)).isEqualTo(name)
    }

    @Test
    fun invalidDestinationEvenWhenConfigured() {
        listOf(
            "http://matrix.example.org", "https://name@matrix.example.org", "$origin/path",
            "$origin?next", "$origin#next", "https://matrix.example.org:0", "https://matrix.example.org:65536",
            "https://matrix.example.org:08448", "matrix.example.org", "https://matrix.example.org:",
        ).forEach {
            assertThat(policy.resolve(it, pin(it), hosts)).isNull()
        }
    }
}

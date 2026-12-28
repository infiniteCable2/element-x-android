/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.appconfig

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.security.MessageDigest

class MatrixAccountPolicyTest {
    private val policy = MatrixAccountPolicy
    private val origin = "https://matrix.example.org:8448"
    private val hosts = object : HomeserverConnectionPolicy {
        override fun isAllowed(urlOrServerName: String) = true
    }

    private fun pin(url: String) = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        .joinToString("") { "%02x".format(it) }

    @Test
    fun disabledByDefaultAndNoLabInRelease() {
        for (debug in listOf(true, false)) {
            assertThat(policy.selectDigest(debug, false, "")).isNull()
            assertThat(policy.selectDigest(debug, false, "invalid")).isNull()
            assertThat(policy.selectDigest(debug, true, pin(origin))).isNull()
        }
        assertThat(policy.selectDigest(false, true, "")).isNull()
        assertThat(policy.selectDigest(true, true, "")).isEqualTo(pin("https://127.0.0.1:48261"))
        assertThat(policy.matches(origin, null, hosts)).isFalse()
    }

    @Test
    fun exactDestinationAndExistingHostLockAreBothRequired() {
        val configured = policy.selectDigest(false, false, pin(origin))
        assertThat(policy.matches(origin, configured, hosts)).isTrue()
        assertThat(policy.matches("$origin/", configured, hosts)).isTrue()
        val denied = object : HomeserverConnectionPolicy {
            override fun isAllowed(urlOrServerName: String) = false
        }
        assertThat(policy.matches(origin, configured, denied)).isFalse()
        listOf("https://matrix.example.org", "$origin/", "https://elsewhere.example.org:8448", "https://127.0.0.1:48261").forEach {
            assertThat(policy.matches("$it/", configured, hosts)).isFalse()
        }
    }

    @Test
    fun invalidDestinationEvenWhenConfigured() {
        listOf(
            "http://matrix.example.org", "https://name@matrix.example.org", "$origin/path",
            "$origin?next", "$origin#next", "https://matrix.example.org:0", "https://matrix.example.org:65536",
            "https://matrix.example.org:08448", "matrix.example.org", "https://matrix.example.org:",
        ).forEach {
            assertThat(policy.matches(it, pin(it), hosts)).isFalse()
        }
    }
}

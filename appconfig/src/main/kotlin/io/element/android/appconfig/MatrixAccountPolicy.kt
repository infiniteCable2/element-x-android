/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.appconfig

import java.net.URI
import java.security.MessageDigest

/** Extra restriction shared by account management and one-time sign-in. It never grants a role. */
object MatrixAccountPolicy {
    private val digest = selectDigest(BuildConfig.DEBUG, BuildConfig.MATRIX_ACCOUNT_LAB, BuildConfig.MATRIX_ACCOUNT_ORIGIN_SHA256)
    val enabled: Boolean get() = digest != null

    fun accepts(url: String): Boolean = matches(url, digest, LockedHomeserverPolicy)

    internal fun selectDigest(debug: Boolean, lab: Boolean, pin: String): String? = when {
        lab -> if (debug && pin.isEmpty()) sha256("https://127.0.0.1:48261") else null
        pin.matches(Regex("[0-9a-f]{64}")) -> pin
        else -> null
    }

    // Only direct deployments where the Matrix server name is also the HTTPS authority.
    internal fun matches(url: String, pin: String?, hosts: HomeserverConnectionPolicy): Boolean {
        if (pin == null || !hosts.isAllowed(url)) return false
        val origin = url.removeSuffix("/")
        val uri = runCatching { URI(origin) }.getOrNull() ?: return false
        val host = uri.host ?: return false
        if (uri.port != -1 && uri.port !in 1..65535) return false
        val port = if (uri.port == -1) "" else ":${uri.port}"
        return origin == "https://$host$port" && sha256(origin) == pin
    }

    private fun sha256(origin: String): String = MessageDigest.getInstance("SHA-256")
        .digest(origin.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.appconfig

import java.net.URI
import java.security.MessageDigest

/** Pin both the exact client API origin and the Matrix ID server name. This never grants a role. */
object MatrixAccountPolicy {
    private val digest = selectDigest(BuildConfig.DEBUG, BuildConfig.MATRIX_ACCOUNT_LAB, BuildConfig.MATRIX_ACCOUNT_ENDPOINT_SHA256)
    val enabled: Boolean get() = digest != null

    fun serverName(url: String): String? = resolve(url, digest, LockedHomeserverPolicy)

    internal fun selectDigest(debug: Boolean, lab: Boolean, pin: String): String? = when {
        lab -> if (debug && pin.isEmpty()) fingerprint("https://127.0.0.1:48261", "127.0.0.1:48261") else null
        pin.matches(Regex("[0-9a-f]{64}")) -> pin
        else -> null
    }

    // Some deployments expose the client API on a port that is not part of local Matrix IDs.
    // Exactly one pair is configured. Neither a QR code nor a login response chooses the destination.
    internal fun resolve(url: String, pin: String?, hosts: HomeserverConnectionPolicy): String? {
        if (pin == null || !hosts.isAllowed(url)) return null
        val origin = url.removeSuffix("/")
        val uri = runCatching { URI(origin) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val authority = if (uri.port == -1) host else "$host:${uri.port}"
        if (origin != "https://$authority") return null
        return setOf(host, authority).singleOrNull { fingerprint(origin, it) == pin }
    }

    private fun fingerprint(origin: String, serverName: String): String = MessageDigest.getInstance("SHA-256")
        .digest("$origin\n$serverName".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

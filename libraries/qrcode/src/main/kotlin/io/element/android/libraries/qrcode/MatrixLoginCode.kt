/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.libraries.qrcode

/** An opaque one-time code and expected Matrix ID. Never use scanned data for the destination URL. */
class MatrixLoginCode private constructor(val account: String, val code: String) {
    fun matches(server: String, selectedName: String): Boolean {
        val name = selectedName.trim()
        return account.substringAfter(':') == server &&
            (name.isEmpty() || name == account || name == account.substringBefore(':').removePrefix("@"))
    }

    companion object {
        private const val MARKER = "MATRIX-LOCAL-LOGIN"
        private val user = Regex("@[a-z][a-z0-9._-]{0,47}:[!-~]+")
        private val token = Regex("[!-~]{16,256}")

        fun encode(account: String, code: String): String {
            require(account.length <= 255 && user.matches(account) && token.matches(code))
            return "$MARKER\n$account\n$code"
        }

        fun scan(bytes: ByteArray, server: String, selectedName: String): MatrixLoginCode? {
            if (bytes.size !in 1..540) return null
            val parts = bytes.decodeToString().split('\n', limit = 4)
            if (parts.size != 3 || parts.first() != MARKER) return null
            val account = parts[1]
            val code = parts[2]
            if (account.length > 255 || !user.matches(account) || !token.matches(code)) return null
            return MatrixLoginCode(account, code).takeIf { it.matches(server, selectedName) }
        }
    }
}

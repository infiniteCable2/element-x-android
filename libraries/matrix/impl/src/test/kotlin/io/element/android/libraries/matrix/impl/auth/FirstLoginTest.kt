/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.libraries.matrix.impl.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstLoginTest {
    private val server = "https://127.0.0.1:48261"
    private val expected = "@member:127.0.0.1:48261"
    private val example = """{"user_id":"$expected","device_id":"TEST","access_token":"synthetic"}"""

    @Test
    fun onlyExactOriginAndLocalAccount() {
        assertTrue(FirstLogin.accepts("$server/"))
        listOf("http://127.0.0.1:48261", "$server/prefix", "$server?x", "$server@elsewhere", "https://127.0.0.1").forEach {
            assertFalse(FirstLogin.accepts(it))
        }
        assertEquals(expected, FirstLogin.target("member"))
        assertEquals(expected, FirstLogin.target(expected))
        listOf("@member:elsewhere", "member:elsewhere", "@member", "member/other").forEach {
            assertThrows(IllegalArgumentException::class.java) { FirstLogin.target(it) }
        }
    }

    @Test
    fun oneShotPostWithoutCodeInUrlOrHeaders() {
        val code = "test-only-credential"
        val request = FirstLogin.request(server, code)
        assertEquals("$server/_matrix/client/v3/login", request.url.toString())
        assertEquals("POST", request.method)
        assertTrue(requireNotNull(request.body).isOneShot())
        assertFalse(request.toString().contains(code))
        assertThrows(IllegalArgumentException::class.java) { FirstLogin.request(server, "short") }
        assertThrows(IllegalArgumentException::class.java) { FirstLogin.request("https://elsewhere", code) }
    }

    @Test
    fun validatesAccountAndDoesNotUseAnAdvertisedRedirect() {
        val json = example.dropLast(1) + ""","well_known":{"m.homeserver":{"base_url":"https://elsewhere/"}}}"""
        val session = FirstLogin.decode(expected, json)
        assertEquals("$server/", session.homeserverUrl)
        assertEquals(expected, session.userId)
        assertEquals("TEST", session.deviceId)
        listOf(example.replace("member", "other"), example.replace("TEST", ""), example.replace("\"synthetic\"", "true"), "{}").forEach {
            assertThrows(IllegalArgumentException::class.java) { FirstLogin.decode(expected, it) }
        }
    }
}

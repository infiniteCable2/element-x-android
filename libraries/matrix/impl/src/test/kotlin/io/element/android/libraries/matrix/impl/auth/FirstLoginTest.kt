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

    private val login = requireNotNull(FirstLogin.forServer("$server/") { "127.0.0.1:48261" })

    @Test
    fun onlyExactOriginAndLocalAccount() {
        assertTrue(FirstLogin.forServer(server) { null } == null)
        assertEquals(expected, login.target("member"))
        assertEquals(expected, login.target(expected))
        listOf("@member:elsewhere", "member:elsewhere", "@member", "member/other").forEach {
            assertThrows(IllegalArgumentException::class.java) { login.target(it) }
        }
    }

    @Test
    fun oneShotPostWithoutCodeInUrlOrHeaders() {
        val code = "test-only-credential"
        val request = login.request(code)
        assertEquals("$server/_matrix/client/v3/login", request.url.toString())
        assertEquals("POST", request.method)
        assertTrue(requireNotNull(request.body).isOneShot())
        assertFalse(request.toString().contains(code))
        assertThrows(IllegalArgumentException::class.java) { login.request("short") }
    }

    @Test
    fun validatesAccountAndDoesNotUseAnAdvertisedRedirect() {
        val json = example.dropLast(1) + ""","well_known":{"m.homeserver":{"base_url":"https://elsewhere/"}}}"""
        val session = login.decode(expected, json)
        assertEquals("$server/", session.homeserverUrl)
        assertEquals(expected, session.userId)
        assertEquals("TEST", session.deviceId)
        listOf(example.replace("member", "other"), example.replace("TEST", ""), example.replace("\"synthetic\"", "true"), "{}").forEach {
            assertThrows(IllegalArgumentException::class.java) { login.decode(expected, it) }
        }
    }

    @Test
    fun privateBuildBindsAccountRequestAndSessionToSameCheckedServer() {
        val origin = "https://matrix.example.org:8448"
        val configured = requireNotNull(FirstLogin.forServer(origin) { "matrix.example.org:8448" })
        val account = "@member:matrix.example.org:8448"
        assertEquals(account, configured.target("member"))
        assertThrows(IllegalArgumentException::class.java) { configured.target(expected) }
        assertEquals("$origin/_matrix/client/v3/login", configured.request("synthetic-login-example").url.toString())
        assertThrows(IllegalArgumentException::class.java) { configured.decode(account, example) }
        assertEquals("$origin/", configured.decode(account, example.replace(expected, account)).homeserverUrl)
    }

    @Test
    fun apiPortDoesNotChangeTheConfiguredAccount() {
        val origin = "https://matrix.example.org:8448"
        val configured = requireNotNull(FirstLogin.forServer("$origin/") { "matrix.example.org" })
        val account = "@member:matrix.example.org"
        assertEquals(account, configured.target("member"))
        assertEquals(account, configured.target(account))
        assertThrows(IllegalArgumentException::class.java) { configured.target("$account:8448") }
        val response = example.replace(expected, account)
        assertThrows(IllegalArgumentException::class.java) { configured.decode(account, response.replace(account, "$account:8448")) }
        assertEquals("$origin/", configured.decode(account, response).homeserverUrl)
        assertEquals("$origin/_matrix/client/v3/login", configured.request("synthetic-login-example").url.toString())
    }
}

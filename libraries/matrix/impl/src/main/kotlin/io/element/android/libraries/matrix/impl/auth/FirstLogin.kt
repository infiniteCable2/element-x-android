/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.libraries.matrix.impl.auth

import io.element.android.appconfig.MatrixAccountPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion
import java.util.concurrent.TimeUnit

/** Adapter until the Android SDK exposes Matrix token login. Bind once to the checked client URL. */
internal class FirstLogin private constructor(private val origin: String) {
    companion object {
        private const val MAX_BODY = 16384L

        fun forServer(homeserver: String, allowed: (String) -> Boolean = MatrixAccountPolicy::accepts): FirstLogin? {
            return if (allowed(homeserver)) FirstLogin(homeserver.removeSuffix("/")) else null
        }
    }

    private val serverName = origin.removePrefix("https://")

    fun target(username: String): String {
        val local = username.removePrefix("@").substringBefore(':')
        require(Regex("[a-z][a-z0-9._-]{0,47}").matches(local))
        val expected = "@$local:$serverName"
        require(username == local || username == expected)
        return expected
    }

    private val http by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    internal fun request(code: String): Request {
        require(code.length in 16..256 && code.all { it.code in 33..126 })
        val payload = buildJsonObject {
            put("type", "m.login.token")
            put("token", code)
            put("initial_device_display_name", "Element X Android")
            put("refresh_token", false)
        }
        val body = object : RequestBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                sink.writeUtf8(payload.toString())
            }
        }
        return Request.Builder().url("$origin/_matrix/client/v3/login").post(body).build()
    }

    fun exchange(expected: String, code: String): Session {
        require(target(expected) == expected)
        http.newCall(request(code)).execute().use { response ->
            require(response.code == 200)
            val source = response.body.source()
            require(!source.request(MAX_BODY + 1))
            return decode(expected, source.readUtf8())
        }
    }

    internal fun decode(expected: String, body: String): Session {
        val json = Json.parseToJsonElement(body).jsonObject
        fun field(name: String): String {
            val value = json[name] as? JsonPrimitive
            require(value != null && value.isString && value.content.isNotBlank())
            return value.content
        }
        require(field("user_id") == expected && target(expected) == expected)
        require("refresh_token" !in json && "expires_in_ms" !in json)
        return Session(
            accessToken = field("access_token"),
            refreshToken = null,
            userId = expected,
            deviceId = field("device_id"),
            homeserverUrl = "$origin/",
            slidingSyncVersion = SlidingSyncVersion.UNSTABLE,
            oauthData = null,
        )
    }
}

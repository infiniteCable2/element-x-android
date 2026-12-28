/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.libraries.matrix.impl.auth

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

/** Temporary adapter until the Android SDK exposes Matrix token login. Lab build only. */
internal object FirstLogin {
    private const val SERVER = "127.0.0.1:48261"
    private const val ORIGIN = "https://$SERVER"
    private const val MAX_BODY = 16384L

    fun accepts(homeserver: String) = homeserver == ORIGIN || homeserver == "$ORIGIN/"

    fun target(username: String): String {
        val local = username.removePrefix("@").substringBefore(':')
        require(Regex("[a-z][a-z0-9._-]{0,47}").matches(local))
        val expected = "@$local:$SERVER"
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

    internal fun request(homeserver: String, code: String): Request {
        require(accepts(homeserver))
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
        return Request.Builder().url("$ORIGIN/_matrix/client/v3/login").post(body).build()
    }

    fun exchange(server: String, expected: String, code: String): Session {
        http.newCall(request(server, code)).execute().use { response ->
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
            homeserverUrl = "$ORIGIN/",
            slidingSyncVersion = SlidingSyncVersion.UNSTABLE,
            oauthData = null,
        )
    }
}

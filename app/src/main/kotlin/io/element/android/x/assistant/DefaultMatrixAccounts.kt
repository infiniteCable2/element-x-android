/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.os.SystemClock
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import io.element.android.appconfig.LockedHomeserverPolicy
import io.element.android.features.assistant.impl.EnrolAction
import io.element.android.features.assistant.impl.EnrolCommand
import io.element.android.features.assistant.impl.EnrolInbox
import io.element.android.features.assistant.impl.Enrolments
import io.element.android.features.assistant.impl.decodeEnrolInbox
import io.element.android.features.assistant.impl.decodeEnrolReply
import io.element.android.features.assistant.impl.GrantCommand
import io.element.android.features.assistant.impl.GrantInbox
import io.element.android.features.assistant.impl.MatrixAccounts
import io.element.android.features.assistant.impl.MatrixApproval
import io.element.android.features.assistant.impl.MatrixBinding
import io.element.android.features.assistant.impl.decodeMatrixBinding
import io.element.android.features.assistant.impl.decodeMatrixApproval
import io.element.android.features.assistant.impl.MatrixGrants
import io.element.android.features.assistant.impl.decodeGrantInbox
import io.element.android.features.assistant.impl.decodeGrantResult
import io.element.android.features.assistant.impl.decodeAccounts
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.sessionstorage.api.SessionData
import io.element.android.libraries.sessionstorage.api.SessionStore
import io.element.android.x.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okio.BufferedSink
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class DefaultMatrixAccounts(
    private val sessions: SessionStore,
    private val lock: LockScreenService,
    private val directory: AssistantDirectory,
) : MatrixAccounts {
    override val enabled = BuildConfig.DEBUG && BuildConfig.MATRIX_ACCOUNT_LAB
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    override suspend fun binding(account: SessionId): MatrixBinding? =
        exchange(account, "binding") { body, session, _ ->
            decodeMatrixBinding(body, session.userId, session.deviceId)
        }

    override fun changes(account: SessionId) = combine(
        sessions.managementLoginChanges(account),
        directory.navigation(account).map { it.visible }.distinctUntilChanged(),
        lock.lockState,
        lock.isSetupRequired().distinctUntilChanged(),
    ) { _, _, _, _ -> Unit }

    private suspend fun session(account: SessionId) = sessions.getLatestSession().forManagement(account)?.takeIf {
        enabled && lock.lockState.value == LockScreenLockState.Unlocked &&
            !lock.isSetupRequired().first() && directory.navigation(account).first().visible
    }

    private suspend fun policy(account: SessionId, login: SessionData): MatrixApproval? =
        exchange(account, "policy", expectedLogin = login) { body, session, _ ->
            decodeMatrixApproval(body, session.userId, session.deviceId)
        }

    override val enrolments: Enrolments? = if (!enabled) null else object : Enrolments {
        override suspend fun inbox(account: SessionId): EnrolInbox? {
            val current = session(account) ?: return null
            val approval = policy(account, current) ?: return null
            return exchange(account, "enrol", expectedLogin = current) { body, session, started ->
                decodeEnrolInbox(body, session.userId, session.deviceId, started, approval)
            }
        }

        override suspend fun send(account: SessionId, command: EnrolCommand) =
            exchange(
                account,
                "enrol",
                payload = command::body,
                expectedDevice = command.box.loginDevice,
                expected = if (command.action == EnrolAction.Issue) 201 else 200,
            ) { body, session, started ->
                decodeEnrolReply(body, session.userId, session.deviceId, started, command)
            }
    }

    override val grants: MatrixGrants? = if (!enabled) null else object : MatrixGrants {
        override suspend fun reviewer(account: SessionId): Boolean? = grantsFor(account, true)?.reviewer

        override suspend fun inbox(account: SessionId) = grantsFor(account, false)

        private suspend fun grantsFor(account: SessionId, hint: Boolean): GrantInbox? {
            val current = session(account) ?: return null
            val approval = policy(account, current) ?: return null
            return exchange(account, "grants", hint = hint, expectedLogin = current) { body, session, started ->
                val inbox = decodeGrantInbox(body, session.userId, session.deviceId, started, hint)
                require(!inbox.reviewer || approval == MatrixApproval.Independent)
                inbox.copy(approval = approval)
            }
        }

        override suspend fun send(account: SessionId, command: GrantCommand) =
            exchange(account, "grants", payload = command::body) { body, session, started ->
                decodeGrantResult(body, session.userId, session.deviceId, started, command)
            }
    }

    override suspend fun read(account: SessionId, offset: Int?): MatrixAccounts.Page? =
        exchange(account, if (offset == null) "access" else "accounts", offset) { body, session, started ->
            decodeAccounts(body, session.userId, session.deviceId, offset != null, started)
        }?.takeIf { it.validUntil > SystemClock.elapsedRealtime() }

    private suspend fun <T> exchange(
        account: SessionId,
        endpoint: String,
        offset: Int? = null,
        hint: Boolean = false,
        payload: ((Long) -> String)? = null,
        expectedDevice: String? = null,
        expectedLogin: SessionData? = null,
        expected: Int = 200,
        decode: (String, SessionData, Long) -> T,
    ): T? {
        if (!enabled) return null
        val current = session(account) ?: return null
        if (expectedLogin != null && !sameManagementLogin(expectedLogin, current)) return null
        if (expectedDevice != null && current.deviceId != expectedDevice) return null
        val url = current.homeserverUrl.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.query == null &&
                it.fragment == null && LockedHomeserverPolicy.isAllowed(it.toString())
        } ?: return null
        val path = url.newBuilder().addPathSegments("_synapse/client/io.element.local_management").addPathSegment(endpoint)
        if (hint) path.addQueryParameter("hint", "1")
        if (offset != null) {
            require(offset in 0..999999)
            path.addQueryParameter("offset", offset.toString())
        }
        val builder = Request.Builder().url(path.build()).header("Authorization", "Bearer ${current.accessToken}")
        val started = SystemClock.elapsedRealtime()
        if (payload != null) {
            val content = payload(started)
            builder.post(object : RequestBody() {
                override fun contentType() = "application/json".toMediaType()
                override fun isOneShot() = true
                override fun contentLength() = content.toByteArray().size.toLong()
                override fun writeTo(sink: BufferedSink) {
                    sink.writeUtf8(content)
                }
            })
        }
        val result = withContext(Dispatchers.IO) {
            client.newCall(builder.build()).execute().use { response ->
                if (response.code == 401 || response.code == 403) return@use null
                if (response.code == 404 && endpoint == "binding") return@use null
                if (payload == null && response.code in setOf(502, 503, 504) && response.header("Retry-After") == null) {
                    throw IOException("Matrix account service unavailable")
                }
                check(response.code == expected)
                val source = response.body.source()
                check(!source.request(32769))
                decode(source.readUtf8(), current, started)
            }
        }
        return result?.takeIf { sameManagementLogin(current, session(account)) }
    }
}

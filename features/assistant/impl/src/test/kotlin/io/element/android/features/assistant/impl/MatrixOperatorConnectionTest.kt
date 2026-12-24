/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthEntry
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentity
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentityStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceProof
import io.element.android.features.androidtoolbox.api.OpenClawDeviceTokenSlot
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorBootstrapInvalid
import io.element.android.features.assistant.api.OperatorConfirmationRequired
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannel
import io.element.android.libraries.matrix.api.device.EncryptedDeviceMessage
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test

class MatrixOperatorConnectionTest {
    private val target = OperatorTarget(UserId("@me:test"), RoomId("!dm:test"), UserId("@assistant:test"), DeviceId("GATEWAY"))
    private val identity = object : OpenClawDeviceIdentityStore {
        override suspend fun loadOrCreate() = Result.success(OpenClawDeviceIdentity("operator-id", "public"))
        override suspend fun signV3(claim: OpenClawDeviceAuthClaim): Result<OpenClawDeviceProof> {
            assertThat(claim.role).isEqualTo("operator")
            assertThat(claim.clientMode).isEqualTo("ui")
            return Result.success(OpenClawDeviceProof("operator-id", "public", "fixture", claim.signedAtMs, claim.nonce))
        }
    }

    private class Credentials : OpenClawDeviceAuthStore {
        var entry: OpenClawDeviceAuthEntry? = null
        override suspend fun loadEntry(slot: OpenClawDeviceTokenSlot) = Result.success(entry)
        override suspend fun saveToken(slot: OpenClawDeviceTokenSlot, token: String, scopes: List<String>, replacesStoredToken: String?): Result<Boolean> {
            check(slot.role == "operator" && slot.deviceId == "operator-id" && slot.gatewayId == "GATEWAY")
            if (entry?.token != replacesStoredToken) return Result.success(false)
            entry = OpenClawDeviceAuthEntry(token, slot.role, scopes, 1)
            return Result.success(true)
        }
        override suspend fun clearToken(slot: OpenClawDeviceTokenSlot, onlyIfToken: String?) = error("Unexpected retirement")
    }

    private class Link(val approve: Boolean = true, val invalidateAfterRead: Boolean = false, val invalidCode: Boolean = false) : EncryptedDeviceChannel {
        private val inbox = Channel<EncryptedDeviceMessage>(Channel.UNLIMITED)
        override val messages = inbox.receiveAsFlow()
        override var isActive = true
        var seq = 0
        val methods = mutableListOf<String>()
        var upgradeMethods = emptyList<String>()
        var requested = JsonArray(emptyList())
        var replyId = "upgrade"
        var additionalScope: String? = null
        var requestError: String? = null
        var requestDetail: String? = null
        override suspend fun awaitReady() = Unit

        override suspend fun send(eventType: String, contentJson: String): Result<Unit> {
            check(eventType == "io.openclaw.operator")
            val env = Json.parseToJsonElement(contentJson).jsonObject
            fun reply(frame: JsonObject) {
                val result = buildJsonObject {
                    for (key in listOf("version", "link_id", "room_id")) put(key, env.getValue(key))
                    put("kind", "frame")
                    put("seq", seq++)
                    put("frame", frame)
                }
                check(inbox.trySend(EncryptedDeviceMessage(eventType, result.toString())).isSuccess)
            }
            when (env.getValue("kind").jsonPrimitive.content) {
                "open" -> reply(
                    Json.parseToJsonElement(
                        """{"type":"event","event":"connect.challenge","payload":{"nonce":"fresh","ts":10,"matrixOperatorV1":true}}"""
                    ).jsonObject
                )
                "frame" -> {
                    val req = env.getValue("frame").jsonObject
                    val method = req.getValue("method").jsonPrimitive.content
                    methods.add(method)
                    val params = req.getValue("params").jsonObject
                    val bootstrap = method == "connect" && "bootstrapToken" in params.getValue("auth").jsonObject
                    reply(buildJsonObject {
                        put("type", "res")
                        put("id", req.getValue("id"))
                        val failure = requestError?.takeUnless { method == "connect" }
                        put("ok", approve && failure == null)
                        if (failure != null) {
                            put("error", buildJsonObject {
                                put("code", failure)
                                put("message", "untrusted diagnostic")
                                requestDetail?.let { detail -> put("details", buildJsonObject { put("code", detail) }) }
                            })
                        } else if (!approve) {
                            put("error", buildJsonObject {
                                put("code", if (invalidCode) "UNAUTHORIZED" else "NOT_PAIRED")
                                if (invalidCode) put("details", buildJsonObject { put("code", "AUTH_BOOTSTRAP_TOKEN_INVALID") })
                            })
                        } else if (method == "connect") {
                            put("payload", buildJsonObject {
                            put("type", "hello-ok")
                            put("protocol", 4)
                            put("auth", buildJsonObject {
                                put("role", "operator")
                                put("method", if (bootstrap) "bootstrap-token" else "device-token")
                                put("scopes", params.getValue("scopes"))
                                put("deviceToken", "personal-fixture")
                            })
                            put("features", buildJsonObject {
                                val offered = listOf("node.list", "device.pair.setupNode", "device.pair.nodeStatus", LIST_INVENTORY, UPDATE_INVENTORY)
                                put("methods", JsonArray(if (bootstrap) emptyList() else (offered + upgradeMethods).map(::JsonPrimitive)))
                            })
                        })
                        } else if (method == "device.scopes.requestUpgrade") {
                            requested = params.getValue("scopes") as JsonArray
                            put("payload", buildJsonObject { put("requestId", "upgrade") })
                        } else if (method == "device.scopes.waitUpgrade") {
                            check(params["requestId"] == JsonPrimitive("upgrade"))
                            put("payload", buildJsonObject {
                                put("requestId", replyId)
                                put("status", "approved")
                                put("scopes", JsonArray(requested + listOfNotNull(additionalScope?.let(::JsonPrimitive))))
                                put("deviceToken", "approved-fixture")
                            })
                        } else {
                            put("payload", buildJsonObject { put("nodes", JsonArray(emptyList())) })
                        }
                    })
                    if (method == "node.list" && invalidateAfterRead) isActive = false
                }
            }
            return Result.success(Unit)
        }
    }

    private fun connect(link: Link, credentials: Credentials) =
        MatrixOperatorConnection(target, link, identity, credentials, "fixture", elapsedRealtime = { 10L }) {}

    @Test
    fun `personally approved bootstrap is followed by a fresh device-token link`() = runTest {
        val credentials = Credentials()
        val admission = Link()
        connect(admission, credentials).use("one-time-fixture") { assertThat(it.methods).isEmpty() }
        assertThat(admission.methods).containsExactly("connect")
        val session = Link()
        connect(session, credentials).use(null) {
            assertThat(it.methods).containsExactly("node.list", NODE_STATUS, LIST_INVENTORY)
            it.request("node.list", buildJsonObject {})
        }
        assertThat(session.methods).containsExactly("connect", "node.list").inOrder()
    }

    private val upgrades = listOf("device.scopes.requestUpgrade", "device.scopes.waitUpgrade")

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun gatewayManagementUsesFreshOperatorSessionsForApprovalAndRevocation() = runTest {
        val credentials = Credentials()
        connect(Link(), credentials).use("initial-code") {}
        val links = mutableListOf<Link>()
        val access = object : AssistantOperatorAccess {
            override suspend fun currentTarget(account: UserId) = target
            override suspend fun isPaired(target: OperatorTarget) = credentials.entry != null
            override suspend fun publicIdentity(target: OperatorTarget) = error("No identity change")
            override suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean) = error("Already paired")
            override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T {
                val link = Link().apply { upgradeMethods = upgrades }
                links.add(link)
                return connect(link, credentials).use(null, action = action)
            }
        }
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Devices, this)
        model.show()
        runCurrent()
        val restricted = model.content.value as ConsoleContent.Devices
        assertThat(restricted.canUpgrade).isTrue()
        assertThat(restricted.offer).isNull()
        val original = checkNotNull(credentials.entry)
        model.requestPairingAccess(restricted)
        runCurrent()
        val approved = model.content.value as ConsoleContent.Devices
        assertThat(approved.canUpgrade).isFalse()
        assertThat(approved.offer?.operator).isEqualTo("operator-id")

        // The next connection has only the original read, approval and question scopes again.
        credentials.entry = original
        model.show()
        runCurrent()
        val updated = model.content.value as ConsoleContent.Devices
        assertThat(updated.canUpgrade).isTrue()
        assertThat(updated.offer).isNull()
        assertThat(updated.methods).doesNotContain(NODE_SETUP)
        model.requestPairingAccess(restricted)
        runCurrent()
        val read = listOf("connect", "node.list")
        assertThat(links.map { it.methods }).containsExactly(read, listOf("connect") + upgrades, read, read).inOrder()
    }

    @Test
    fun `inventory management needs a complete offer and a new confirmed session`() = runTest {
        val credentials = Credentials()
        connect(Link(), credentials).use("initial-code") {}
        for (one in upgrades) {
            val partial = Link().apply { upgradeMethods = listOf(one) }
            connect(partial, credentials).use(null) { assertThat(it.canRequestPairingAccess).isFalse() }
            assertThat(partial.methods).containsExactly("connect")
        }
        val link = Link().apply { upgradeMethods = upgrades }
        connect(link, credentials).use(null) {
            assertThat(it.canRequestPairingAccess).isTrue()
            assertThat(it.methods).doesNotContain(UPDATE_INVENTORY)
            it.requestPairingAccess()
            assertThat(it.methods).doesNotContain(UPDATE_INVENTORY)
        }
        assertThat(link.methods).containsExactlyElementsIn(listOf("connect") + upgrades).inOrder()
        assertThat(link.requested.map { it.jsonPrimitive.content })
            .containsExactly("operator.approvals", "operator.pairing", "operator.questions", "operator.read")
        assertThat(credentials.entry?.token).isEqualTo("approved-fixture")
        connect(Link().apply { upgradeMethods = upgrades }, credentials).use(null) {
            assertThat(it.canRequestPairingAccess).isFalse()
            assertThat(it.methods).contains(UPDATE_INVENTORY)
        }
    }

    @Test
    fun `unrelated or overprivileged replies do not grant inventory management`() = runTest {
        for (wrongId in listOf(true, false)) {
            val credentials = Credentials()
            connect(Link(), credentials).use("initial-code") {}
            val link = Link().apply {
                upgradeMethods = upgrades
                if (wrongId) replyId = "different" else additionalScope = "operator.admin"
            }
            val result = runCatching { connect(link, credentials).use(null) { it.requestPairingAccess() } }
            assertThat(result.isFailure).isTrue()
            assertThat(credentials.entry?.scopes).doesNotContain("operator.pairing")
            assertThat(credentials.entry?.token).isEqualTo("personal-fixture")
        }
    }

    @Test
    fun `a recovery code requests the four approved scopes and still needs a fresh link`() = runTest {
        val credentials = Credentials()
        connect(Link(), credentials).use("initial-code") {}
        assertThat(credentials.entry?.scopes).doesNotContain("operator.pairing")
        connect(Link(), credentials).use(null) { assertThat(it.methods).doesNotContain(NODE_SETUP) }
        val recovery = Link()
        connect(recovery, credentials).use("recovery-code", recoverPairing = true) { assertThat(it.methods).isEmpty() }
        assertThat(recovery.methods).containsExactly("connect")
        assertThat(credentials.entry?.scopes).containsExactly("operator.approvals", "operator.pairing", "operator.questions", "operator.read")
        connect(Link(), credentials).use(null) { assertThat(it.methods).containsExactly("node.list", NODE_STATUS, NODE_SETUP, LIST_INVENTORY, UPDATE_INVENTORY) }
    }

    @Test
    fun onlyConfirmedWriteRejectionsAreInventoryDenials() = runTest {
        val credentials = Credentials()
        connect(Link(), credentials).use("recovery-code", recoverPairing = true) {}
        val changed = "DEVICE_INVENTORY_CHANGED"
        val cases = listOf(
            Triple("FORBIDDEN", null, true),
            Triple("INVALID_REQUEST", null, false),
            Triple("INVALID_REQUEST", "OTHER", false),
            Triple("INVALID_REQUEST", changed, true),
            Triple("UNAVAILABLE", changed, false),
            Triple("UNAVAILABLE", null, false),
        )
        for ((code, detail, denied) in cases) {
            for (method in listOf(UPDATE_INVENTORY, LIST_INVENTORY, "node.list")) {
                val link = Link().apply {
                    requestError = code
                    requestDetail = detail
                }
                connect(link, credentials).use(null) { session ->
                    val failure = runCatching { session.request(method, buildJsonObject {}) }.exceptionOrNull()
                    assertThat(failure).isNotNull()
                    assertThat(failure is InventoryUpdateDenied).isEqualTo(denied && method == UPDATE_INVENTORY)
                    assertThat(failure?.message).doesNotContain("untrusted diagnostic")
                }
            }
        }
    }

    @Test
    fun `an explicitly invalid bootstrap is distinct from a missing response`() = runTest {
        val credentials = Credentials()
        val link = Link(approve = false, invalidCode = true)
        val result = runCatching { connect(link, credentials).use("expired-fixture") { error("Unexpected session") } }
        assertThat(result.exceptionOrNull()).isInstanceOf(OperatorBootstrapInvalid::class.java)
        assertThat(credentials.entry).isNull()
    }

    @Test
    fun `unconfirmed bootstrap cannot save a credential or perform an operation`() = runTest {
        val credentials = Credentials()
        val link = Link(approve = false)
        val result = runCatching { connect(link, credentials).use("fixture") { error("Unexpected session") } }
        assertThat(result.exceptionOrNull()).isInstanceOf(OperatorConfirmationRequired::class.java)
        assertThat(credentials.entry).isNull()
        assertThat(link.methods).containsExactly("connect")
    }

    @Test
    fun `a response buffered when the peer lost verification is discarded`() = runTest {
        val credentials = Credentials()
        connect(Link(), credentials).use("fixture") {}
        val link = Link(invalidateAfterRead = true)
        val result = runCatching { connect(link, credentials).use(null) { it.request("node.list", buildJsonObject {}) } }
        assertThat(result.isFailure).isTrue()
        assertThat(link.methods).containsExactly("connect", "node.list").inOrder()
    }
}

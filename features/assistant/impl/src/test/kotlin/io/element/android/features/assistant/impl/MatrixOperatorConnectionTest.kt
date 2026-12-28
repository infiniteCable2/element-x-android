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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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
        override suspend fun loadExisting() = Result.success(OpenClawDeviceIdentity("operator-id", "public"))
        override suspend fun loadOrCreate() = Result.success(OpenClawDeviceIdentity("operator-id", "public"))
        override suspend fun signV3(claim: OpenClawDeviceAuthClaim): Result<OpenClawDeviceProof> {
            assertThat(claim.role).isEqualTo("operator")
            assertThat(claim.clientMode).isEqualTo("ui")
            return Result.success(OpenClawDeviceProof("operator-id", "public", "fixture", claim.signedAtMs, claim.nonce))
        }
    }

    private class Credentials : OpenClawDeviceAuthStore {
        var entry: OpenClawDeviceAuthEntry? = null
        var writes = 0
        var onWrite: (Int) -> Throwable? = { null }
        override suspend fun loadEntry(slot: OpenClawDeviceTokenSlot) = Result.success(entry)
        override suspend fun saveToken(slot: OpenClawDeviceTokenSlot, token: String, scopes: List<String>, replacesStoredToken: String?): Result<Boolean> {
            check(slot.role == "operator" && slot.deviceId == "operator-id" && slot.gatewayId == "GATEWAY")
            onWrite(++writes)?.let { return Result.failure(it) }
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
        var nonce = "fresh"
        var offer: JsonObject? = null
        var offerReply: JsonObject? = null
        var enrollmentOpen: JsonObject? = null
        var enrollmentParams: JsonObject? = null
        var enrollmentList: ((JsonObject) -> JsonObject)? = null
        var rosterReply: ((String, JsonObject) -> JsonObject)? = null
        private lateinit var route: JsonObject

        fun endTransport(reason: String) {
            if (reason == "end") {
                isActive = false
                check(inbox.close())
                return
            }
            val envelope = buildJsonObject {
                for (key in listOf("version", "link_id", "room_id")) put(key, route.getValue(key))
                if (reason == "other") put("link_id", "00000000-0000-4000-8000-000000000001")
                put("kind", if (reason == "invalid") "unknown" else "close")
            }
            check(inbox.trySend(EncryptedDeviceMessage("io.openclaw.operator", envelope.toString())).isSuccess)
        }

        var closed = false
        var management = false
        var managementExpiry = 300010L
        var sendReadPolicy = true
        var actionNonce = "management:action:90f34501-6daf-4ea6-81b8-703fa99ed302"
        var change: JsonObject? = null
        var writeError: String? = null
        var delayedMethod: String? = null
        var replyDelayMs = 0L
        var offerManagement = true
        var extraMethods = emptyList<String>()
        var listedAgents = listOf("main")
        var connectScopes: JsonArray? = null
        var overrideScopes: JsonArray? = null
        val methods = mutableListOf<String>()
        var upgradeMethods = emptyList<String>()
        var supportsPersonal = false
        var offerPersonal = false
        var optedIn = false
        var requested = JsonArray(emptyList())
        var replyId = "upgrade"
        var additionalScope: String? = null
        var connectError: String? = null
        var requestError: String? = null
        var checkDelayMs = 0L
        var checkReply = buildJsonObject { put("registered", true) }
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
                "close" -> closed = true
                "open" -> {
                    route = env
                    enrollmentOpen = env["enrollment"] as? JsonObject
                    reply(buildJsonObject {
                        put("type", "event")
                        put("event", "connect.challenge")
                        put("payload", buildJsonObject {
                            put("nonce", nonce)
                            put("ts", 10)
                            if (management) put("matrixOperatorAccountId", "default")
                            if (offer == null) put("matrixOperatorV1", true)
                            if (supportsPersonal) put("matrixOperatorPersonalPairing", true)
                            offer?.let { put("enrollment", it) }
                        })
                    })
                }
                "frame" -> {
                    val req = env.getValue("frame").jsonObject
                    val method = req.getValue("method").jsonPrimitive.content
                    methods.add(method)
                    val params = req.getValue("params").jsonObject
                    if (method == "connect") connectScopes = params.getValue("scopes") as JsonArray
                    if (enrollmentOpen != null) {
                        enrollmentParams = params
                        reply(buildJsonObject {
                            put("type", "res")
                            put("ok", true)
                            put("id", req.getValue("id"))
                            put("payload", checkNotNull(offerReply))
                        })
                        return Result.success(Unit)
                    }
                    if (method == delayedMethod) delay(replyDelayMs)
                    if ("checkOnly" in params) delay(checkDelayMs)
                    val bootstrap = method == "connect" && "bootstrapToken" in params.getValue("auth").jsonObject
                    reply(buildJsonObject {
                        put("type", "res")
                        put("id", req.getValue("id"))
                        val failure = when {
                            method == "connect" -> connectError
                            change?.get("method") == JsonPrimitive(method) -> writeError
                            else -> requestError
                        }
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
                            put("controlUiUrl", "https://gateway.example.org/control")
                            put("protocol", 4)
                            put("auth", buildJsonObject {
                                put("role", "operator")
                                put("method", if (bootstrap) "bootstrap-token" else "device-token")
                                put("scopes", overrideScopes ?: params.getValue("scopes"))
                                if (!management) put("deviceToken", "personal-fixture")
                            })
                            put("features", buildJsonObject {
                                val capability = JsonPrimitive("operator.pairing.personal.request")
                                optedIn = capability in (params.getValue("caps") as JsonArray)
                                if (offerPersonal) put("capabilities", JsonArray(listOf(capability)))
                                val offered = if (management) {
                                    if (offerManagement) put("capabilities", JsonArray(listOf(JsonPrimitive("operator.management"))))
                                    check(JsonPrimitive("operator.management") in (params.getValue("caps") as JsonArray))
                                    listOf("users.management.begin", "users.management.confirm", "users.management.close", "users.enrollment.list")
                                } else listOf("node.list", "device.pair.setupNode", "device.pair.nodeStatus", LIST_INVENTORY, UPDATE_INVENTORY)
                                put("methods", JsonArray(if (bootstrap) emptyList() else (offered + upgradeMethods + extraMethods).map(::JsonPrimitive)))
                            })
                        })
                        } else if (method == "agents.list") {
                            put("payload", buildJsonObject {
                                put("agents", JsonArray(listedAgents.map { agent -> buildJsonObject { put("id", agent) } }))
                            })
                        } else if (rosterReply != null && method in setOf(MemberInvitation.OPTIONS, MANAGEMENT_ROLE, MANAGEMENT_MODEL)) {
                            put("payload", checkNotNull(rosterReply)(method, params))
                        } else if (method == "users.enrollment.list" && enrollmentList != null) {
                            put("payload", checkNotNull(enrollmentList)(params))
                        } else if (method == "users.management.begin" && "checkOnly" in params) {
                            check(params == buildJsonObject {
                                put("confirmationId", "separate")
                                put("checkOnly", true)
                            })
                            put("payload", checkReply)
                        } else if (method == "users.management.begin") {
                            check(params["confirmationId"] == JsonPrimitive("separate"))
                            put("payload", buildJsonObject {
                                change = params["action"]?.jsonObject
                                put("nonce", if (change == null) "management:90f34501-6daf-4ea6-81b8-703fa99ed302" else actionNonce)
                                put("ts", 10)
                            })
                        } else if (method == "users.management.confirm") {
                            check("auth" !in params)
                            check(params.getValue("device").jsonObject["id"] == JsonPrimitive("separate"))
                            put("payload", buildJsonObject {
                                if (change == null) {
                                    put("expiresAtMs", managementExpiry)
                                    if (sendReadPolicy) {
                                        val reads = listOf(
                                            "users.enrollment.list", MemberInvitation.OPTIONS, MANAGEMENT_STATUS,
                                            "$MANAGEMENT_MODEL:read", "$MANAGEMENT_MODEL:preview", "$MANAGEMENT_ROLE:options",
                                        )
                                        put("readOperations", JsonArray(reads.map(::JsonPrimitive)))
                                    }
                                } else {
                                    check(params.getValue("device").jsonObject["nonce"] == JsonPrimitive(actionNonce))
                                    put("confirmed", true)
                                }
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
    fun gatewayClosureRetiresAPendingManagementDecision() = pendingDecision("close")

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun disconnectDuringProofRetiresAPendingManagementDecision() = runTest {
        val credentials = Credentials().apply { entry = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1) }
        val link = Link().apply { management = true }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        val unlock = CompletableDeferred<Unit>()
        var prompting = false
        val result = async {
            runCatching {
                connect(link, credentials).useManagement(owner, {}, { claim ->
                    prompting = true
                    try {
                        unlock.await()
                        OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
                    } finally {
                        prompting = false
                    }
                }) { error("Unexpected session") }
            }
        }
        runCurrent()
        assertThat(prompting).isTrue()
        link.endTransport("close")
        runCurrent()
        assertThat(prompting).isFalse()
        assertThat(result.isCompleted).isTrue()
        unlock.complete(Unit)
        assertThat(result.await().isFailure).isTrue()
        assertThat(link.methods).containsExactly("connect", "users.management.begin").inOrder()
    }

    @Test
    fun invalidCarrierRetiresAPendingManagementDecision() = pendingDecision("invalid")

    @Test
    fun lostSubscriptionRetiresAPendingManagementDecision() = pendingDecision("end")

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun pendingDecision(reason: String) = runTest {
        val credentials = Credentials().apply { entry = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1) }
        val link = Link().apply { management = true }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        val approve = CompletableDeferred<Unit>()
        lateinit var stale: AssistantOperatorSession
        var reviewing = false
        var attempted = false
        val attempt = async {
            runCatching {
                connect(link, credentials).useManagement(owner, {}, { claim ->
                    OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
                }) { session ->
                    session.request("users.enrollment.list", buildJsonObject {})
                    stale = session
                    reviewing = true
                    try {
                        approve.await()
                        attempted = true
                    } finally {
                        reviewing = false
                    }
                }
            }
        }
        runCurrent()
        assertThat(reviewing).isTrue()
        link.endTransport("other")
        runCurrent()
        assertThat(reviewing).isTrue()
        link.endTransport(reason)
        runCurrent()
        assertThat(reviewing).isFalse()
        assertThat(attempt.isCompleted).isTrue()
        approve.complete(Unit)
        runCurrent()
        assertThat(attempt.await().isFailure).isTrue()
        assertThat(attempted).isFalse()
        assertThat(runCatching { stale.request("users.enrollment.list", buildJsonObject {}) }.isFailure).isTrue()
        assertThat(link.methods).containsExactly("connect", "users.management.begin", "users.management.confirm", "users.enrollment.list").inOrder()
    }

    @Test
    fun onlyExplicitLoginRefusalIndicatesDeniedAccessAndPreservesCredentials() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        for (code in listOf("FORBIDDEN", "UNAVAILABLE", "INVALID_REQUEST", "NOT_PAIRED", "UNAUTHORIZED")) {
            val link = Link().apply { connectError = code }
            val failure = runCatching { connect(link, credentials).use(null) { error("Unexpected session") } }.exceptionOrNull()
            assertThat(checkNotNull(failure) is OperatorSignInDenied).isEqualTo(code == "FORBIDDEN")
            assertThat(failure is OperatorConfirmationRequired).isEqualTo(code == "NOT_PAIRED")
            assertThat(failure.message.orEmpty()).doesNotContain("untrusted diagnostic")
            assertThat(link.methods).containsExactly("connect")
            assertThat(credentials.entry).isSameInstanceAs(saved)
            assertThat(credentials.writes).isEqualTo(0)
        }
        val link = Link().apply { requestError = "FORBIDDEN" }
        connect(link, credentials).use(null) { session ->
            val failure = runCatching { session.request("node.list", buildJsonObject {}) }.exceptionOrNull()
            assertThat(checkNotNull(failure) is OperatorSignInDenied).isFalse()
        }
        assertThat(link.methods).containsExactly("connect", "node.list").inOrder()
    }

    @Test
    fun peopleDirectoryWithoutInvitationsSurvivesManagementDiscovery() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        val link = Link().apply { management = true; extraMethods = listOf(MANAGEMENT_DIRECTORY) }
        val methods = connect(link, credentials).inspectManagement("operator-id", null) {}.methods
        assertThat(methods).containsExactly("users.enrollment.list", MANAGEMENT_DIRECTORY)
        assertThat(link.methods).containsExactly("connect")
        assertThat(link.closed).isTrue()
        assertThat(ManagementSection.available(methods)).containsExactly(ManagementSection.Requests, ManagementSection.People, ManagementSection.Key)
    }

    @Test
    fun previouslyConfirmedKeyRequiresLiveRegistrationOnThisOperator() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        suspend fun inspect(link: Link): ManagementOffer {
            link.management = true
            val offer = connect(link, credentials).inspectManagement("operator-id", "separate") {}
            assertThat(link.methods).containsExactly("connect", "users.management.begin").inOrder()
            assertThat(link.closed).isTrue()
            assertThat(credentials.entry).isSameInstanceAs(saved)
            return offer
        }
        val current = inspect(Link())
        assertThat(current.sections("separate")).containsExactly(ManagementSection.Requests, ManagementSection.Key)
        assertThat(current.sections("other")).containsExactly(ManagementSection.Key)
        for (link in listOf(
            Link().apply { requestError = "FORBIDDEN" },
            Link().apply { checkReply = buildJsonObject { put("registered", false) } },
            Link().apply { checkReply = buildJsonObject { put("registered", "true") } },
            Link().apply { checkReply = buildJsonObject { put("registered", true); put("nonce", "unexpected") } },
        )) {
            val offer = inspect(link)
            assertThat(offer.confirmedKey).isNull()
            assertThat(offer.sections("separate")).containsExactly(ManagementSection.Key)
        }
    }

    @Test
    fun managementDiscoveryUsesOnlyConnectAndClosesWithoutStartingConfirmation() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        val link = Link().apply { management = true }
        val methods = connect(link, credentials).inspectManagement("operator-id", null) {}.methods
        assertThat(ManagementSection.available(methods)).containsExactly(ManagementSection.Requests, ManagementSection.Key)
        assertThat(link.methods).containsExactly("connect")
        assertThat(link.connectScopes).isEqualTo(JsonArray(listOf(JsonPrimitive("operator.pairing"))))
        assertThat(link.closed).isTrue()
        assertThat(credentials.entry).isSameInstanceAs(saved)
        for (invalid in listOf(
            Link(false).apply { management = true },
            Link().apply { management = true; offerManagement = false },
            Link().apply { management = true; extraMethods = listOf("users.create") },
            Link().apply { management = true; overrideScopes = JsonArray(listOf(JsonPrimitive("operator.admin"))) },
        )) {
            assertThat(runCatching { connect(invalid, credentials).inspectManagement("operator-id", null) {} }.isFailure).isTrue()
            assertThat(invalid.methods).containsExactly("connect")
            assertThat(invalid.closed).isTrue()
        }
        val changed = Link().apply { management = true }
        assertThat(runCatching { connect(changed, credentials).inspectManagement("different", null) {} }.isFailure).isTrue()
        val locked = Link().apply { management = true }
        assertThat(runCatching {
            connect(locked, credentials).inspectManagement("operator-id", null) { check(locked.methods.isEmpty()) }
        }.isFailure).isTrue()
        assertThat(locked.closed).isTrue()
        assertThat(credentials.entry).isSameInstanceAs(saved)
    }

    @Test
    fun lostModelReplyReadsOnlyTheStoredSettingOnANewConfirmedManagementLink() = runTest {
        val credentials = Credentials().apply { entry = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1) }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        var prompts = 0
        val sign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof = { claim ->
            prompts++
            OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
        }
        val header = """"agentId":"main","before":"demo/first","inherited":"demo/default","fallbackCount":1"""
        val plan = "550e8400-e29b-41d4-a716-446655440002"
        val review = "550e8400-e29b-41d4-a716-446655440000"
        val write = Link().apply {
            management = true
            extraMethods = listOf(MANAGEMENT_MODEL)
            rosterReply = { method, params ->
                check(method == MANAGEMENT_MODEL)
                val response = when (params["operation"]) {
                    JsonPrimitive("read") -> """{$header,"reviewId":"$review","choices":["demo/second"],"canInherit":true}"""
                    JsonPrimitive("preview") -> """{$header,"planId":"$plan","value":"demo/second","effect":"reload"}"""
                    else -> error("Unexpected model operation")
                }
                Json.parseToJsonElement(response).jsonObject
            }
        }
        val pending = connect(write, credentials).useManagement(owner, {}, sign) { session ->
            val edit = AgentModelChoice.read(session, ManagementDirectory.Agent("main", null, "demo/first", "agent"))
            edit.preview(session, "demo/second")
            edit.confirm.complete(true)
            val expected = AgentModelCheck(session, edit)
            write.writeError = "UNAVAILABLE"
            assertThat(runCatching { edit.apply(session) }.isFailure).isTrue()
            write.writeError = null
            expected
        }
        assertThat(write.closed).isTrue()
        assertThat(write.methods).containsExactly(
            "connect", "users.management.begin", "users.management.confirm", MANAGEMENT_MODEL, MANAGEMENT_MODEL,
            "users.management.begin", "users.management.confirm", MANAGEMENT_MODEL, "users.management.close",
        ).inOrder()
        val read = Link().apply {
            management = true
            extraMethods = listOf(MANAGEMENT_MODEL)
            rosterReply = { method, params ->
                check(method == MANAGEMENT_MODEL && params == buildJsonObject { put("operation", "read"); put("agentId", "main") })
                val current = header.replace("demo/first", "demo/second")
                Json.parseToJsonElement("""{$current,"reviewId":"$review","choices":["demo/first"],"canInherit":true}""").jsonObject
            }
        }
        val result = connect(read, credentials).useManagement(owner, {}, sign) { pending.read(it) }
        assertThat(result).isEqualTo(R.string.agent_model_pinned)
        assertThat(prompts).isEqualTo(3)
        assertThat(read.methods).containsExactly(
            "connect", "users.management.begin", "users.management.confirm", MANAGEMENT_MODEL, "users.management.close",
        ).inOrder()
        assertThat(read.closed).isTrue()
    }

    @Test
    fun uncertainRoleWriteIsCheckedOnANewConfirmedLinkWithNoSecondWrite() = runTest {
        val credentials = Credentials().apply { entry = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1) }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        var prompts = 0
        val sign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof = { claim ->
            prompts++
            OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
        }
        val options = MemberInvitation.OPTIONS
        val role = """{"agentId":"main","role":"helper","scopes":["operator.read","operator.questions"]}"""
        fun roster(current: String) = Json.parseToJsonElement(
            """{"entries":[{"reviewId":"46e16f4a-32ed-4e31-b112-601521f1fb75","profileId":"member","displayName":"Example",${current.drop(1)}]}""",
        ).jsonObject
        val write = Link().apply {
            management = true
            extraMethods = listOf(options, MANAGEMENT_ROLE)
            rosterReply = { method, params ->
                if (method == options) {
                    check(params == buildJsonObject { put("existing", true) })
                    roster("""{"agentId":"main","role":"member","scopes":["operator.read"]}""")
                } else {
                    check(params["operation"] == JsonPrimitive("options"))
                    Json.parseToJsonElement("""{"entries":[$role]}""").jsonObject
                }
            }
        }
        val pending = connect(write, credentials).useManagement(owner, {}, sign) { session ->
            val editor = MemberRoles(session)
            val member = editor.load().people.single()
            val selected = editor.options(member).choices.single()
            val expected = MemberAccessCheck.role(session, member, selected)
            write.writeError = "UNAVAILABLE"
            assertThat(runCatching { editor.apply(selected) }.isFailure).isTrue()
            write.writeError = null
            expected
        }
        assertThat(write.closed).isTrue()
        assertThat(write.methods).containsExactly(
            "connect", "users.management.begin", "users.management.confirm", options, MANAGEMENT_ROLE,
            "users.management.begin", "users.management.confirm", MANAGEMENT_ROLE, "users.management.close",
        ).inOrder()
        val read = Link().apply {
            management = true
            extraMethods = listOf(options)
            rosterReply = { method, params ->
                check(method == options && params == buildJsonObject { put("existing", true) })
                roster(role)
            }
        }
        val result = connect(read, credentials).useManagement(owner, {}, sign) { pending.read(it) }
        assertThat(result).isEqualTo(R.string.member_access_role)
        assertThat(prompts).isEqualTo(3)
        assertThat(read.methods).containsExactly(
            "connect", "users.management.begin", "users.management.confirm", options, "users.management.close",
        ).inOrder()
        assertThat(read.closed).isTrue()
    }

    @Test
    fun signedInboxRecheckUsesTheSameOperatorWithoutAnotherPrompt() = runTest {
        signedInboxRecheck(empty = false)
    }

    @Test
    fun signedEmptyInboxNoticesItsFirstInvitationWithoutAnotherPrompt() = runTest {
        signedInboxRecheck(empty = true)
    }

    private suspend fun signedInboxRecheck(empty: Boolean) {
        val credentials = Credentials().apply { entry = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1) }
        val link = Link().apply {
            management = true
            enrollmentList = { params ->
                if (params.isEmpty() && empty) {
                    Json.parseToJsonElement("""{"entries":[]}""").jsonObject
                } else if (params.isEmpty()) {
                    Json.parseToJsonElement(
                        """{"entries":[{"id":"46e16f4a-32ed-4e31-b112-601521f1fb75","profileId":"member","role":null,
                            "expiresAtMs":1234567890123,"identity":{"channelId":"matrix","accountId":"default","senderId":"@member:example.org"},
                            "scopes":["operator.read"]}]}"""
                    ).jsonObject
                } else {
                    check(params == buildJsonObject { put("checkOnly", true) })
                    buildJsonObject { put("current", false) }
                }
            }
        }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        var prompts = 0
        connect(link, credentials).useManagement(owner, {}, { claim ->
            prompts++
            OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
        }) { session ->
            val review = EnrollmentReview(session)
            val rows = review.load()
            if (empty) assertThat(rows).isEmpty() else assertThat(rows).hasSize(1)
            assertThat(review.awaitCurrent(CompletableDeferred<Unit>())).isNull()
            for (row in rows) {
                assertThat(runCatching { review.decide(row, EnrollmentDecision.Revoke) }.isFailure).isTrue()
            }
        }
        assertThat(prompts).isEqualTo(1)
        assertThat(link.methods).containsExactly(
            "connect", "users.management.begin", "users.management.confirm",
            "users.enrollment.list", "users.enrollment.list", "users.management.close",
        ).inOrder()
        assertThat(link.closed).isTrue()
    }

    @Test
    fun signedReviewChecksOnlyWhileIdleAndRejectsLateAcceptance() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        val sign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof = { claim ->
            OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
        }
        val link = Link().apply { management = true }
        connect(link, credentials).useManagement(owner, {}, sign) { session ->
            delay(GATEWAY_SNAPSHOT_MS - 1)
            assertThat(link.methods.count { it == "users.management.begin" }).isEqualTo(1)
            delay(2)
            assertThat(link.methods.count { it == "users.management.begin" }).isEqualTo(2)
            session.request("users.enrollment.list", buildJsonObject {})
        }
        assertThat(link.methods.count { it == "users.management.confirm" }).isEqualTo(1)
        assertThat(link.closed).isTrue()
        for (scenario in listOf("withdraw", "invalid", "timeout")) {
            val review = Link().apply { management = true }
            val failure = runCatching {
                connect(review, credentials).useManagement(owner, {}, sign) { session ->
                    when (scenario) {
                        "withdraw" -> review.requestError = "FORBIDDEN"
                        "invalid" -> review.checkReply = buildJsonObject { put("registered", "true") }
                    }
                    review.checkDelayMs = if (scenario == "timeout") 20_000L else 500L
                    delay(GATEWAY_SNAPSHOT_MS + 50L)
                    session.request("users.enrollment.list", buildJsonObject {})
                }
            }
            assertThat(failure.exceptionOrNull()).isInstanceOf(ManagementReviewEnded::class.java)
            assertThat(review.methods).doesNotContain("users.enrollment.list")
            assertThat(review.closed).isTrue()
        }
        val writing = Link().apply {
            management = true
            extraMethods = listOf(MANAGEMENT_SETTINGS)
            delayedMethod = MANAGEMENT_SETTINGS
            replyDelayMs = GATEWAY_SNAPSHOT_MS + 5_000L
        }
        connect(writing, credentials).useManagement(owner, {}, sign) { session ->
            session.request(MANAGEMENT_SETTINGS, buildJsonObject { put("operation", "apply") })
        }
        assertThat(writing.methods.count { it == "users.management.begin" }).isEqualTo(2)
        assertThat(writing.methods.count { it == MANAGEMENT_SETTINGS }).isEqualTo(1)
        assertThat(credentials.entry).isSameInstanceAs(saved)
    }

    @Test
    fun changingAnActionRequiresFreshAuthorizationAndNeverReplaysTheMutation() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        val params = buildJsonObject { put("operation", "apply"); put("planId", "reviewed") }
        val sign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof = { claim ->
            OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
        }
        for (scenario in listOf("accept", "cancel", "timeout", "wrong-domain", "old-server")) {
            val link = Link().apply {
                management = true
                extraMethods = listOf(MANAGEMENT_SETTINGS)
                if (scenario == "wrong-domain") actionNonce = actionNonce.replace("action:", "")
                sendReadPolicy = scenario != "old-server"
            }
            var prompts = 0
            var submissions = 0
            val result = runCatching {
                connect(link, credentials).useManagement(owner, {}, sign, { method, change, claim ->
                    prompts++
                    check(method == MANAGEMENT_SETTINGS && change == params)
                    check(claim.nonce == link.actionNonce)
                    check(link.change == buildJsonObject { put("method", method); put("params", change) })
                    if (scenario == "cancel") error("Cancelled")
                    if (scenario == "timeout") delay(30_001)
                    sign(claim)
                }, beforeWrite = { submissions++ }) { session ->
                    session.request(MANAGEMENT_SETTINGS, params)
                }
            }
            assertThat(result.isSuccess).isEqualTo(scenario == "accept")
            assertThat(submissions).isEqualTo(if (scenario == "accept") 1 else 0)
            assertThat(prompts).isEqualTo(if (scenario in setOf("wrong-domain", "old-server")) 0 else 1)
            assertThat(link.methods.count { it == MANAGEMENT_SETTINGS }).isEqualTo(if (scenario == "accept") 1 else 0)
            assertThat(link.closed).isTrue()
        }
    }
    @Test
    fun dashboardNeedsConfirmedStatusAccessEvenWhenAnnouncedToAllSessions() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        connect(Link(), credentials).use(null) { session ->
            assertThat(session.controlUiUrl).isNull()
        }
        val link = Link().apply { management = true; extraMethods = listOf(MANAGEMENT_STATUS) }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        val sign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof = { claim ->
            OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
        }
        connect(link, credentials).useManagement(owner, {}, sign) { session ->
            assertThat(session.controlUiUrl).isEqualTo("https://gateway.example.org/control")
        }
        for (invalid in listOf("http://gateway.example.org/", "https://user@gateway.example.org/", "https://gateway.example.org/?code=x", "https://gateway.example.org/#secret")) {
            assertThat(MatrixOperatorConnection.trustedDashboard(invalid)).isNull()
        }
    }

    @Test
    fun reloadWaitIsLimitedToConfigWritesAndCannotOutliveManagement() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        val sign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof = { claim ->
            OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
        }
        suspend fun attempt(method: String, operation: String, delayMs: Long, lifetime: Long = 300_000L): Boolean {
            val link = Link().apply {
                management = true
                extraMethods = listOf(method)
                delayedMethod = method
                replyDelayMs = delayMs
                managementExpiry = 10L + lifetime
            }
            val result = runCatching {
                connect(link, credentials).useManagement(owner, {}, sign) { session ->
                    check(session.operatorId == "operator-id")
                    session.request(method, buildJsonObject { put("operation", operation) })
                }
            }
            assertThat(link.methods.count { it == method }).isEqualTo(1)
            assertThat(link.closed).isTrue()
            if (result.isFailure) {
                assertThat(result.exceptionOrNull()).isInstanceOf(kotlinx.coroutines.TimeoutCancellationException::class.java)
            }
            return result.isSuccess
        }
        for (method in listOf(MANAGEMENT_NODES, MANAGEMENT_SETTINGS, MANAGEMENT_SITES, MANAGEMENT_OFFERS, MANAGEMENT_MODEL, MANAGEMENT_AGENT_NAME, MANAGEMENT_AGENT_REMOVAL, MANAGEMENT_SUSPENSION)) {
            assertThat(attempt(method, "apply", 15_712L)).isTrue()
            assertThat(attempt(method, "preview", 15_712L)).isFalse()
            assertThat(attempt(method, "list", 15_712L)).isFalse()
            assertThat(attempt(method, "apply", 90_001L)).isFalse()
            assertThat(attempt(method, "apply", 20_000L, lifetime = 18_000L)).isFalse()
        }
        assertThat(attempt(MANAGEMENT_ASSIGNMENT, "apply", 15_712L)).isFalse()
        assertThat(attempt(MANAGEMENT_ROLE, "apply", 15_712L)).isFalse()
        assertThat(attempt(MANAGEMENT_ROLE, "createReadRole", 15_712L)).isTrue()
        assertThat(attempt(MANAGEMENT_ROLE, "createReadRole", 90_001L)).isFalse()
        assertThat(attempt(MANAGEMENT_ROLE, "createReadRole", 20_000L, lifetime = 18_000L)).isFalse()
        assertThat(credentials.entry).isSameInstanceAs(saved)
    }

    @Test
    fun onlyExplicitDenialWhileConfirmingInvalidatesTheLastManagementLogin() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        for (code in listOf("FORBIDDEN", "UNAVAILABLE", "INVALID_REQUEST")) {
            val link = Link().apply { management = true }
            val failure = runCatching {
                connect(link, credentials).useManagement(owner, {}, { claim ->
                    // The owner can revoke the key while the biometric prompt is open.
                    link.requestError = code
                    OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
                }) {
                    error("Unexpected management session")
                }
            }.exceptionOrNull()
            assertThat(checkNotNull(failure) is ManagementStartDenied).isEqualTo(code == "FORBIDDEN")
            assertThat(failure.message).doesNotContain("untrusted diagnostic")
            assertThat(link.methods).containsExactly("connect", "users.management.begin", "users.management.confirm").inOrder()
            assertThat(link.closed).isTrue()
            assertThat(credentials.entry).isSameInstanceAs(saved)
        }
    }

    @Test
    fun distinguishesRefusedManagementStartFromUnconfirmedErrorsBeforeSigning() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        for (code in listOf("FORBIDDEN", "UNAVAILABLE", "INVALID_REQUEST")) {
            val link = Link().apply {
                management = true
                requestError = code
            }
            val failure = runCatching {
                connect(link, credentials).useManagement(owner, {}, { error("Unexpected signature") }) {
                    error("Unexpected management session")
                }
            }.exceptionOrNull()
            assertThat(checkNotNull(failure) is ManagementStartDenied).isEqualTo(code == "FORBIDDEN")
            assertThat(failure.message).doesNotContain("untrusted diagnostic")
            assertThat(link.methods).containsExactly("connect", "users.management.begin").inOrder()
            assertThat(link.closed).isTrue()
            assertThat(credentials.entry).isSameInstanceAs(saved)
        }
    }

    @Test
    fun `management uses a fresh limited link and only offered actions without changing the saved login`() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        val link = Link().apply { management = true }
        val owner = OpenClawDeviceIdentity("separate", "another-public")
        val empty = buildJsonObject {}
        val sign: suspend (OpenClawDeviceAuthClaim) -> OpenClawDeviceProof = { claim ->
            OpenClawDeviceProof(owner.deviceId, owner.publicKey, "signed", claim.signedAtMs, claim.nonce)
        }
        connect(link, credentials).useManagement(owner, {}, sign) { session ->
            assertThat(session.channelAccountId).isEqualTo("default")
            assertThat(session.methods).containsExactly("users.enrollment.list")
            assertThat(session.controlUiUrl).isNull()
            assertThat(runCatching { session.request("users.enrollment.invite", empty) }.isFailure).isTrue()
            assertThat(runCatching { session.request("device.pair.approve", empty) }.isFailure).isTrue()
            session.request("users.enrollment.list", empty)
        }
        assertThat(link.connectScopes).isEqualTo(JsonArray(listOf(JsonPrimitive("operator.pairing"))))
        assertThat(link.methods).containsExactly(
            "connect", "users.management.begin", "users.management.confirm", "users.enrollment.list", "users.management.close"
        ).inOrder()
        assertThat(credentials.entry).isSameInstanceAs(saved)
        for (invalidExpiry in listOf(10L, 300011L)) {
            val invalid = Link().apply { management = true; managementExpiry = invalidExpiry }
            var accepted = false
            val result = runCatching { connect(invalid, credentials).useManagement(owner, {}, sign) { accepted = true } }
            assertThat(result.isFailure).isTrue()
            assertThat(accepted).isFalse()
            assertThat(invalid.methods).containsExactly("connect", "users.management.begin", "users.management.confirm").inOrder()
            assertThat(credentials.entry).isSameInstanceAs(saved)
        }
        val missing = Link().apply { management = true; offerManagement = false }
        assertThat(runCatching { connect(missing, credentials).useManagement(owner, {}, sign) {} }.isFailure).isTrue()
        assertThat(missing.methods).containsExactly("connect")
        val offered = Link().apply { management = true; extraMethods = listOf(PERSONAL_AGENT, PERSONAL_DEVICES, MANAGEMENT_STATUS, MANAGEMENT_SETTINGS, MANAGEMENT_ROLE, MANAGEMENT_ASSIGNMENT) }
        connect(offered, credentials).useManagement(owner, {}, sign) {
            assertThat(it.methods).containsAtLeast(PERSONAL_AGENT, MANAGEMENT_ROLE, MANAGEMENT_ASSIGNMENT)
            assertThat(ManagementSection.available(it.methods)).containsExactly(
                ManagementSection.Requests, ManagementSection.Key, ManagementSection.People, ManagementSection.Devices,
                ManagementSection.Gateway, ManagementSection.Settings,
            )
        }
        val wider = Link().apply { management = true; extraMethods = listOf("users.create") }
        assertThat(runCatching { connect(wider, credentials).useManagement(owner, {}, sign) {} }.isFailure).isTrue()
        assertThat(wider.methods).containsExactly("connect")
        val locked = Link().apply { management = true }
        var active = true
        val result = runCatching {
            connect(locked, credentials).useManagement(owner, { check(active) }, { active = false; sign(it) }) {}
        }
        assertThat(result.isFailure).isTrue()
        assertThat(locked.methods).containsExactly("connect", "users.management.begin").inOrder()
        assertThat(credentials.entry).isSameInstanceAs(saved)
    }

    @Test
    fun `everyday login never signs a management challenge even if the gateway sends one`() = runTest {
        val credentials = Credentials()
        val link = Link().apply { nonce = "management:90f34501-6daf-4ea6-81b8-703fa99ed302" }
        var signatures = 0
        val signer = object : OpenClawDeviceIdentityStore by identity {
            override suspend fun signV3(claim: OpenClawDeviceAuthClaim): Result<OpenClawDeviceProof> {
                signatures++
                return identity.signV3(claim)
            }
        }
        val connection = MatrixOperatorConnection(target, link, signer, credentials, "fixture", elapsedRealtime = { 10L }) {}
        assertThat(runCatching { connection.use("fixture") {} }.isFailure).isTrue()
        assertThat(signatures).isEqualTo(0)
        assertThat(link.methods).isEmpty()
        assertThat(credentials.entry).isNull()
    }

    @Test
    fun `owner confirmation consumes one prompt and cannot sign for an everyday key or a retired connection`() = runTest {
        val registered = OpenClawDeviceIdentity("owner-id", "owner-public")
        val personal = identity.loadOrCreate().getOrThrow()
        val nonce = "management:90f34501-6daf-4ea6-81b8-703fa99ed302"
        var time = 0L
        var current = true
        fun pending(value: String = nonce, key: OpenClawDeviceIdentity = registered) = ManagementConfirmation(
            buildJsonObject {
                put("ts", 10)
                put("nonce", value)
            },
            key, personal, "fixture", elapsed = { time },
        ) { check(current) }
        var count = 0
        fun signed(claim: OpenClawDeviceAuthClaim): OpenClawDeviceProof {
            count++
            assertThat(claim.token).isNull()
            assertThat(claim.nonce).isEqualTo(nonce)
            assertThat(claim.scopes).containsExactly("operator.admin")
            return OpenClawDeviceProof(registered.deviceId, registered.publicKey, "fixture", claim.signedAtMs, claim.nonce)
        }
        assertThat(runCatching { pending(key = personal) }.isFailure).isTrue()
        assertThat(runCatching { pending(value = nonce.substringAfter(":")) }.isFailure).isTrue()
        val active = pending()
        val proof = active.confirm { signed(it) }
        assertThat(proof.containsKey("auth")).isFalse()
        assertThat(proof.getValue("device").jsonObject.getValue("id")).isEqualTo(JsonPrimitive(registered.deviceId))
        assertThat(runCatching { active.confirm { signed(it) } }.isFailure).isTrue()
        val closed = pending()
        closed.close()
        assertThat(runCatching { closed.confirm { signed(it) } }.isFailure).isTrue()
        assertThat(count).isEqualTo(1)
        assertThat(runCatching { pending().confirm { identity.signV3(it).getOrThrow() } }.isFailure).isTrue()
        val denied = pending()
        assertThat(runCatching { denied.confirm { error("Denied") } }.isFailure).isTrue()
        assertThat(runCatching { denied.confirm { signed(it) } }.isFailure).isTrue()
        val locked = pending()
        assertThat(runCatching { locked.confirm { locked.close(); signed(it) } }.isFailure).isTrue()
        assertThat(runCatching { pending().confirm { time += 30_000L; signed(it) } }.isFailure).isTrue()
        assertThat(runCatching { pending().confirm { current = false; signed(it) } }.isFailure).isTrue()
        assertThat(count).isEqualTo(4)
    }

    @Test
    fun `invitation proof uses the native key without sending an existing grant or starting a session`() = runTest {
        val credentials = Credentials()
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read"), 1)
        credentials.entry = saved
        val link = Link()
        val nonce = "90f34501-6daf-4ea6-81b8-703fa99ed302"
        val challenge = buildJsonObject {
            put("ts", 10)
            put("nonce", nonce)
        }
        val requested = listOf("operator.read", "operator.questions")
        val signer = object : OpenClawDeviceIdentityStore by identity {
            override suspend fun signV3(claim: OpenClawDeviceAuthClaim): Result<OpenClawDeviceProof> {
                assertThat(claim.token).isNull()
                assertThat(claim.scopes).isEqualTo(requested)
                assertThat(claim.nonce).isEqualTo(nonce)
                return identity.signV3(claim)
            }
        }
        var checks = 0
        val connection = MatrixOperatorConnection(target, link, signer, credentials, "fixture", elapsedRealtime = { 10L }) { checks++ }
        val params = connection.enrollmentProof(challenge, requested)
        assertThat(checks).isEqualTo(2)
        assertThat(params.keys).containsExactly("minProtocol", "maxProtocol", "client", "role", "caps", "scopes", "device")
        assertThat(params.getValue("role")).isEqualTo(JsonPrimitive("operator"))
        assertThat(params.getValue("device").jsonObject.getValue("nonce")).isEqualTo(JsonPrimitive(nonce))
        assertThat(params.getValue("scopes")).isEqualTo(JsonArray(requested.map(::JsonPrimitive)))
        assertThat(credentials.entry).isSameInstanceAs(saved)
        assertThat(link.methods).isEmpty()
        for (invalid in listOf(listOf("operator.questions"), requested + "operator.admin", requested + "operator.pairing", requested + "operator.read")) {
            assertThat(runCatching { connection.enrollmentProof(challenge, invalid) }.isFailure).isTrue()
        }
        val malformed = buildJsonObject {
            put("ts", 10)
            put("nonce", "unexpected|input")
        }
        assertThat(runCatching { connection.enrollmentProof(malformed, requested) }.isFailure).isTrue()
        assertThat(checks).isEqualTo(2)
    }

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

    private fun setup(scopes: String = "\"operator.read\"") =
        """{"operatorId":"operator-id","bootstrapToken":"setup-fixture","expiresAtMs":100,"scopes":[$scopes]}"""

    @Test
    fun `restricted setup persists on reconnect and ignores over-advertised methods`() = runTest {
        val credentials = Credentials()
        val admission = Link()
        connect(admission, credentials).use(setup()) { assertThat(it.methods).isEmpty() }
        val read = JsonArray(listOf(JsonPrimitive("operator.read")))
        assertThat(admission.connectScopes).isEqualTo(read)
        assertThat(credentials.entry?.scopes).containsExactly("operator.read")
        val session = Link().apply { extraMethods = listOf("question.list", "approval.resolve") }
        connect(session, credentials).use(null) {
            assertThat(it.methods).contains("node.list")
            assertThat(it.methods).doesNotContain("approval.resolve")
            assertThat(it.methods).doesNotContain("question.list")
        }
        assertThat(session.connectScopes).isEqualTo(read)
    }

    @Test
    fun personalRoleRestrictionLimitsTheSessionWithoutReplacingTheDeviceGrant() = runTest {
        val credentials = Credentials()
        val admission = setup("\"operator.read\",\"operator.pairing.personal\"")
        connect(Link(), credentials).use(admission) {}
        val original = checkNotNull(credentials.entry).scopes
        val read = JsonArray(listOf(JsonPrimitive("operator.read")))
        repeat(2) {
            val restricted = Link().apply { overrideScopes = read }
            connect(restricted, credentials).use(null) {
                assertThat(it.methods).contains(LIST_INVENTORY)
                assertThat(it.methods).containsNoneOf(NODE_SETUP, UPDATE_INVENTORY)
                assertThat(it.personalNodeSetup).isFalse()
                assertThat(runCatching { it.request(NODE_SETUP, buildJsonObject {}) }.isFailure).isTrue()
            }
            assertThat(restricted.methods).containsExactly("connect")
            assertThat(credentials.entry?.scopes).isEqualTo(original)
        }
        val resumed = Link()
        connect(resumed, credentials).use(null) {
            assertThat(it.personalNodeSetup).isTrue()
            assertThat(it.methods).containsAtLeast(NODE_SETUP, UPDATE_INVENTORY)
        }
        assertThat(resumed.connectScopes).isEqualTo(JsonArray(original.map(::JsonPrimitive)))
    }

    @Test
    fun replacementCredentialDoesNotInheritThePreviousPersonalScope() = runTest {
        val credentials = Credentials().apply {
            entry = OpenClawDeviceAuthEntry("previous", "operator", listOf("operator.read", "operator.pairing.personal"), 1)
        }
        val reduced = Link().apply { overrideScopes = JsonArray(listOf(JsonPrimitive("operator.read"))) }
        connect(reduced, credentials).use(null) { assertThat(it.methods).doesNotContain(NODE_SETUP) }
        assertThat(credentials.entry?.scopes).containsExactly("operator.read")
        assertThat(credentials.entry?.token).isEqualTo("personal-fixture")
        connect(Link(), credentials).use(null) { assertThat(it.methods).doesNotContain(NODE_SETUP) }
    }

    @Test
    fun personalPairingCannotBecomeAnOperatorUpgrade() = runTest {
        val credentials = Credentials()
        val admission = setup("\"operator.read\",\"operator.pairing.personal\"")
        connect(Link(), credentials).use(admission) { assertThat(it.methods).isEmpty() }
        val link = Link().apply {
            extraMethods = listOf(NODE_SETUP, UPDATE_INVENTORY, "device.pair.approve", "device.token.revoke", "users.create")
            upgradeMethods = listOf("device.scopes.requestUpgrade", "device.scopes.waitUpgrade")
        }
        connect(link, credentials).use(null) {
            assertThat(it.methods).containsAtLeast(NODE_SETUP, UPDATE_INVENTORY)
            assertThat(it.methods).containsNoneOf("device.pair.approve", "device.token.revoke", "users.create")
            assertThat(it.canRequestPairingAccess).isFalse()
        }
        val mixed = setup("\"operator.read\",\"operator.pairing.personal\",\"operator.pairing\"")
        for (recovery in listOf(false, true)) {
            val result = runCatching { connect(Link(), Credentials()).use(mixed, recoverPairing = recovery) {} }
            assertThat(result.isFailure).isTrue()
        }
    }

    @Test
    fun `restricted recovery restores only the approved scopes`() = runTest {
        val credentials = Credentials()
        val recovery = setup("\"operator.read\",\"operator.pairing\"")
        connect(Link(), credentials).use(recovery, recoverPairing = true) {}
        assertThat(credentials.entry?.scopes).containsExactly("operator.read", "operator.pairing")
    }

    @Test
    fun `invalid setup is discarded before sending any secret`() = runTest {
        for (code in listOf(
            setup().replace("operator-id", "other"),
            setup().replace("100", "10"),
            setup().dropLast(1),
            setup("\"operator.questions\""),
            setup("\"operator.read\",\"operator.read\""),
            setup("\"operator.read\",\"operator.admin\""),
            setup("\"operator.read\",\"operator.pairing\""),
        )) {
            val link = Link()
            val credentials = Credentials()
            val error = runCatching { connect(link, credentials).use(code) {} }.exceptionOrNull()
            assertThat(error).isInstanceOf(OperatorBootstrapInvalid::class.java)
            generateSequence(error) { it.cause }.forEach {
                assertThat(it).isInstanceOf(OperatorBootstrapInvalid::class.java)
                assertThat(it.message).isNull()
            }
            assertThat(link.methods).isEmpty()
            assertThat(credentials.entry).isNull()
        }
    }

    @Test
    fun `a widened hello cannot replace a limited credential`() = runTest {
        val credentials = Credentials()
        val link = Link().apply { overrideScopes = JsonArray(listOf(JsonPrimitive("operator.read"), JsonPrimitive("operator.questions"))) }
        assertThat(runCatching { connect(link, credentials).use(setup()) {} }.isFailure).isTrue()
        assertThat(credentials.entry).isNull()
    }

    @Test
    fun personalUpgradeNegotiatesOnlyTheReviewedScopeAndRequiresAFreshLogin() = runTest {
        val credentials = Credentials().apply { entry = OpenClawDeviceAuthEntry("saved", "operator", listOf("operator.read"), 1) }
        val legacy = Link()
        connect(legacy, credentials).use(null) { assertThat(it.pairingRequestScope).isNull() }
        assertThat(legacy.optedIn).isFalse()
        val unsolicited = Link().apply {
            offerPersonal = true
            upgradeMethods = upgrades
        }
        assertThat(runCatching { connect(unsolicited, credentials).use(null) {} }.isFailure).isTrue()
        val personal = MatrixOperatorConnection.PERSONAL_PAIRING
        for (extra in listOf("operator.pairing", personal, null)) {
            val channel = Link().apply {
                supportsPersonal = true
                offerPersonal = true
                upgradeMethods = upgrades
                additionalScope = extra
            }
            connect(channel, credentials).use(null) {
                assertThat(channel.optedIn).isTrue()
                assertThat(it.pairingRequestScope).isEqualTo(personal)
                assertThat(runCatching { it.requestPairingAccess() }.isSuccess).isEqualTo(extra == null)
                assertThat(it.methods).doesNotContain(UPDATE_INVENTORY)
            }
            assertThat(channel.requested.map { it.jsonPrimitive.content }).containsExactly(personal, "operator.read")
            if (extra != null) assertThat(credentials.entry?.scopes).containsExactly("operator.read")
        }
        assertThat(credentials.entry?.token).isEqualTo("approved-fixture")
        connect(Link().apply { supportsPersonal = true }, credentials).use(null) {
            assertThat(it.pairingRequestScope).isNull()
            assertThat(it.methods).contains(UPDATE_INVENTORY)
            assertThat(it.methods).doesNotContain("device.pair.approve")
        }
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
        connect(Link(), credentials).use(null) {
            assertThat(it.methods).containsExactly("node.list", NODE_STATUS, NODE_SETUP, LIST_INVENTORY, UPDATE_INVENTORY)
        }
    }

    @Test
    fun inventoryWriteCanAwaitReloadWithoutExtendingReadsOrResending() = runTest {
        val credentials = Credentials()
        connect(Link(), credentials).use("recovery-code", recoverPairing = true) {}
        suspend fun attempt(method: String, delayMs: Long): Boolean {
            val link = Link().apply {
                delayedMethod = method
                replyDelayMs = delayMs
            }
            val result = runCatching {
                connect(link, credentials).use(null) { session ->
                    session.request(method, buildJsonObject {
                        if (method == UPDATE_INVENTORY) put("action", "room.create")
                    })
                }
            }
            assertThat(link.methods.count { it == method }).isEqualTo(1)
            assertThat(link.closed).isTrue()
            if (result.isFailure) {
                assertThat(result.exceptionOrNull()).isInstanceOf(kotlinx.coroutines.TimeoutCancellationException::class.java)
            }
            return result.isSuccess
        }
        assertThat(attempt(UPDATE_INVENTORY, 15_712L)).isTrue()
        assertThat(attempt(UPDATE_INVENTORY, 90_001L)).isFalse()
        assertThat(attempt(LIST_INVENTORY, 15_712L)).isFalse()
        assertThat(attempt("node.list", 15_712L)).isFalse()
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
            for (method in listOf(UPDATE_INVENTORY, LIST_INVENTORY, "node.list", NODE_STATUS)) {
                val link = Link().apply {
                    requestError = code
                    requestDetail = detail
                }
                connect(link, credentials).use(null) { session ->
                    val failure = runCatching { session.request(method, buildJsonObject {}) }.exceptionOrNull()
                    assertThat(failure).isNotNull()
                    assertThat(failure is InventoryUpdateDenied).isEqualTo(denied && method == UPDATE_INVENTORY)
                    assertThat(failure is NodeStatusDenied).isEqualTo(code == "FORBIDDEN" && method == NODE_STATUS)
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

    private val invitation = "90f34501-6daf-4ea6-81b8-703fa99ed302"
    private val applicant = "50f34501-6daf-4ea6-81b8-703fa99ed302"

    internal fun invitationConnection(status: Boolean): MatrixOperatorConnection {
        val link = if (status) {
            offerLink("status", ""","status":"approved","approvedScopes":["operator.read"]""")
        } else {
            offerLink("apply")
        }
        return connect(link, Credentials())
    }

    private fun offerLink(operation: String, extra: String = "") = Link().apply {
        nonce = "55f34501-6daf-4ea6-81b8-703fa99ed302"
        offer = Json.parseToJsonElement(
            """{"id":"$invitation","operation":"$operation","expiresAtMs":600010,"scopes":["operator.questions","operator.read"]}"""
        ).jsonObject
        offerReply = Json.parseToJsonElement("""{"requestId":"$applicant","expiresAtMs":600010$extra}""").jsonObject
    }

    @Test
    fun enrollmentReviewsBeforeSigningAndOnlyAcceptsANarrowedReceipt() = runTest {
        val saved = OpenClawDeviceAuthEntry("fixture", "operator", listOf("operator.read", "operator.pairing"), 1)
        val credentials = Credentials().apply { entry = saved }
        val preview = offerLink("apply")
        val offer = connect(preview, credentials).inspectInvitation(invitation)
        assertThat(preview.methods).isEmpty()
        assertThat(preview.enrollmentOpen).isEqualTo(Json.parseToJsonElement("""{"id":"$invitation","operation":"apply"}"""))
        val application = offerLink("apply")
        val receipt = connect(application, credentials).applyForAccess(offer)
        assertThat(receipt).isEqualTo(PersonalReceipt(applicant, EnrollmentOutcome.Pending, emptyList(), "operator-id"))
        assertThat(application.methods).containsExactly("connect")
        assertThat(application.enrollmentParams!!.keys).doesNotContain("auth")
        val status = offerLink("status", ""","status":"approved","approvedScopes":["operator.read"]""")
        val decision = connect(status, credentials).checkApplication(invitation)
        assertThat(decision).isEqualTo(PersonalReceipt(applicant, EnrollmentOutcome.Approved, listOf("operator.read"), "operator-id"))
        assertThat(status.enrollmentOpen).isEqualTo(Json.parseToJsonElement("""{"id":"$invitation","operation":"status"}"""))
        assertThat(status.enrollmentParams!!.keys).doesNotContain("auth")
        assertThat(credentials.entry).isSameInstanceAs(saved)
    }

    @Test
    fun noSilentApplicationChangedOfferGrantOrLogin() = runTest {
        val credentials = Credentials()
        val offer = connect(offerLink("apply"), credentials).inspectInvitation(invitation)
        for (reviewed in listOf(offer.copy(invitation = applicant), offer.copy(expiresAt = 42), offer.copy(scopes = listOf("operator.read")))) {
            val changed = offerLink("apply")
            assertThat(runCatching { connect(changed, credentials).applyForAccess(reviewed) }.isFailure).isTrue()
            assertThat(changed.methods).isEmpty()
        }
        val wrong = offerLink("apply")
        assertThat(runCatching { connect(wrong, credentials).checkApplication(invitation) }.isFailure).isTrue()
        assertThat(wrong.methods).isEmpty()
        val bad = listOf(
            ""","status":"approved","approvedScopes":["operator.read"],"agentId":"wrong path"""",
            ""","status":"pending","agentId":"main"""",
            ""","status":"approved","approvedScopes":["operator.read","operator.approvals"]""",
            ""","status":"pending","deviceToken":"fixture"""",
            ""","status":"approved","approvedScopes":["operator.admin"]""",
            ""","status":"rejected","approvedScopes":["operator.read"]""",
            ""","type":"hello-ok"""",
        )
        for (extra in bad) {
            val link = offerLink("status", extra)
            assertThat(runCatching { connect(link, credentials).checkApplication(invitation) }.isFailure).isTrue()
            assertThat(link.methods).containsExactly("connect")
        }
        assertThat(credentials.entry).isNull()
    }

    private fun activationLink(operator: String = "operator-id", scopes: String = "\"operator.read\"") = Link().apply {
        nonce = invitation
        offer = Json.parseToJsonElement(
            """{"id":"$invitation","operation":"activate","expiresAtMs":600010,"scopes":["operator.read"]}"""
        ).jsonObject
        offerReply = Json.parseToJsonElement(
            """{"operatorId":"$operator","bootstrapToken":"fixture-only","expiresAtMs":600010,"scopes":[$scopes]}"""
        ).jsonObject
    }

    private fun approvalLink() = offerLink("status", ""","status":"approved","approvedScopes":["operator.read"]""")
    private val grant = PersonalReceipt(applicant, EnrollmentOutcome.Approved, listOf("operator.read"), "operator-id")

    @Test
    fun interruptedFirstWriteRetriesOnlyLocalIoOnce() = runTest {
        val setup = checkNotNull(connect(activationLink(), Credentials()).collectSetup(invitation, grant))
        for (failures in 1..2) {
            val store = Credentials().apply { onWrite = { if (it <= failures) java.io.IOException() else null } }
            val link = Link()
            val result = runCatching { connect(link, store).loginAfterApproval(grant, setup) }
            assertThat(result.isSuccess).isEqualTo(failures == 1)
            assertThat(store.entry != null).isEqualTo(failures == 1)
            assertThat(store.writes).isEqualTo(2)
            assertThat(link.methods).containsExactly("connect")
            assertThat(link.closed).isTrue()
        }
        val store = Credentials()
        val other = OpenClawDeviceAuthEntry("winner", "operator", grant.granted, 1)
        store.onWrite = {
            store.entry = other
            if (it == 1) java.io.IOException() else null
        }
        assertThat(runCatching { connect(Link(), store).loginAfterApproval(grant, setup) }.isFailure).isTrue()
        assertThat(store.entry).isSameInstanceAs(other)
        val locked = Credentials().apply { onWrite = { SecurityException() } }
        assertThat(runCatching { connect(Link(), locked).loginAfterApproval(grant, setup) }.isFailure).isTrue()
        assertThat(locked.writes).isEqualTo(1)
        val disconnected = Link()
        val offline = Credentials().apply {
            onWrite = {
                disconnected.isActive = false
                java.io.IOException()
            }
        }
        assertThat(runCatching { connect(disconnected, offline).loginAfterApproval(grant, setup) }.isFailure).isTrue()
        assertThat(offline.writes).isEqualTo(1)
        assertThat(offline.entry).isNull()
    }

    @Test
    fun checkedResumeRejectsSubstitutionsBeforeRegistering() = runTest {
        val store = Credentials().apply { entry = OpenClawDeviceAuthEntry("saved", "operator", grant.granted, 1) }
        val approval = grant.copy(agentId = "main")
        val link = Link().apply { extraMethods = listOf("agents.list") }
        val connection = EnrollmentLink(target) { connect(link, store) }
        for (mismatch in listOf(
            approval.copy(fingerprint = "different"),
            approval.copy(granted = listOf("operator.questions", "operator.read")),
            approval.copy(outcome = EnrollmentOutcome.Withdrawn),
        )) {
            assertThat(runCatching { connection.savedAccess(mismatch) }.isFailure).isTrue()
        }
        assertThat(link.methods).isEmpty()
        assertThat(runCatching { connection.savedAccess(approval.copy(agentId = "other")) }.isFailure).isTrue()
        assertThat(link.methods).containsExactly("connect", "agents.list").inOrder()
        assertThat(link.enrollmentOpen).isNull()
    }

    @Test
    fun finishApprovalUsesThreeSeparateProofsAndReconnectsOnlyWithSavedAccess() = runTest {
        val credentials = Credentials()
        val activation = activationLink()
        val setup = Link()
        val reconnect = Link()
        val steps = ArrayDeque(listOf(approvalLink(), activation, setup, reconnect))
        val session = EnrollmentLink(target) { connect(steps.removeFirst(), credentials) }
        session.finish(invitation, grant)
        assertThat(steps).isEmpty()
        assertThat(activation.enrollmentOpen?.get("operation")).isEqualTo(JsonPrimitive("activate"))
        assertThat(activation.enrollmentParams?.containsKey("auth")).isFalse()
        assertThat(credentials.entry?.scopes).isEqualTo(grant.granted)
        assertThat(setup.methods).containsExactly("connect")
        assertThat(reconnect.methods).containsExactly("connect")
        // A retry after local persistence must not collect another setup.
        val untouched = Link()
        steps.addAll(listOf(approvalLink(), untouched, Link()))
        session.finish(invitation, grant)
        assertThat(untouched.methods).isEmpty()
        assertThat(untouched.enrollmentOpen).isNull()
    }

    @Test
    fun rejectUnreviewedSetupAndNeverOverwriteAnotherGrant() = runTest {
        val credentials = Credentials()
        for (link in listOf(activationLink("foreign"), activationLink(scopes = "\"operator.read\",\"operator.questions\""), approvalLink())) {
            assertThat(runCatching { connect(link, credentials).collectSetup(invitation, grant) }.isFailure).isTrue()
        }
        val unused = activationLink()
        assertThat(runCatching { connect(unused, credentials).collectSetup(invitation, grant.copy(fingerprint = "foreign")) }.isFailure).isTrue()
        assertThat(credentials.entry).isNull()
        credentials.entry = OpenClawDeviceAuthEntry("existing", "operator", listOf("operator.read", "operator.pairing"), 1)
        assertThat(runCatching { connect(unused, credentials).collectSetup(invitation, grant) }.isFailure).isTrue()
        assertThat(unused.enrollmentOpen).isNull()
        val stale = EnrollmentLink(target) { connect(approvalLink(), credentials) }
        assertThat(runCatching { stale.finish(invitation, grant.copy(requestId = invitation)) }.isFailure).isTrue()
        assertThat(credentials.entry?.scopes).contains("operator.pairing")
    }

    private val flowCredentials = Credentials()

    internal fun savedPhoneStep(): MatrixOperatorConnection {
        return connect(Link().apply { extraMethods = listOf("agents.list") }, flowCredentials)
    }

    @Test
    fun approvalRefreshRejectsChangedGrantsAndUnrelatedDecisions() {
        val rejected = grant.copy(outcome = EnrollmentOutcome.Rejected, granted = emptyList())
        assertThat(rejected.checkedAfter(grant)).isEqualTo(rejected)
        assertThat(grant.checkedAfter(grant)).isEqualTo(grant)
        for (invalid in listOf(
            rejected.copy(requestId = invitation),
            rejected.copy(fingerprint = "other"),
            rejected.copy(outcome = EnrollmentOutcome.Pending),
            grant.copy(agentId = "changed"),
            grant.copy(granted = listOf("operator.read", "operator.questions")),
        )) {
            assertThat(runCatching { invalid.checkedAfter(grant) }.isFailure).isTrue()
        }
        assertThat(runCatching { grant.checkedAfter(rejected) }.isFailure).isTrue()
    }

    private val setupScopes = JsonArray(MatrixOperatorConnection.INITIAL_SCOPES.map(::JsonPrimitive))

    private fun operatorOffer(operation: String, extra: String = "") = offerLink(operation, extra).apply {
        offer = JsonObject(checkNotNull(offer) + ("scopes" to setupScopes))
    }

    internal fun operatorStep(index: Int): MatrixOperatorConnection {
        val link = when (index) {
            1, 2 -> operatorOffer("apply")
            3, 4, 7 -> operatorOffer("status", ""","status":"approved","approvedScopes":$setupScopes,"operatorSetup":true""")
            5, 8 -> operatorOffer("activate").apply {
                offerReply = Json.parseToJsonElement(
                    """{"operatorId":"operator-id","bootstrapToken":"fixture-only","expiresAtMs":600010,"scopes":$setupScopes}"""
                ).jsonObject
            }
            6 -> Link(approve = false)
            9, 10 -> Link()
            else -> error("Unexpected link")
        }
        return connect(link, flowCredentials)
    }

    @Test
    fun operatorReceiptRequiresTheExactInitialGrantAndNoAgent() = runTest {
        val store = Credentials()
        val accepted = ""","status":"approved","approvedScopes":$setupScopes,"operatorSetup":true"""
        val receipt = connect(operatorOffer("status", accepted), store).checkApplication(invitation)
        assertThat(receipt.operatorSetup).isTrue()
        assertThat(receipt.agentId).isNull()
        assertThat(runCatching { receipt.checkedAfter(receipt.copy(operatorSetup = false)) }.isFailure).isTrue()
        for (extra in listOf(
            accepted + ""","agentId":"main"""",
            accepted.replace("true", "false"),
            accepted.replace("true", "\"true\""),
            accepted.replace(setupScopes.toString(), """["operator.read"]"""),
            ""","status":"pending","operatorSetup":true""",
            ""","status":"rejected","operatorSetup":true""",
        )) {
            val invalid = operatorOffer("status", extra)
            assertThat(runCatching { connect(invalid, store).checkApplication(invitation) }.isFailure).isTrue()
        }
        assertThat(store.entry).isNull()
    }

    internal fun declinedStep(): MatrixOperatorConnection = connect(
        offerLink("status", ""","status":"rejected""""), flowCredentials
    )

    internal fun invitationStep(index: Int): MatrixOperatorConnection {
        val link = when (index) {
            1, 2 -> offerLink("apply")
            3, 4 -> offerLink("status", ""","status":"approved","approvedScopes":["operator.read"],"agentId":"main"""")
            5 -> activationLink()
            6, 7 -> Link()
            8 -> Link().apply { extraMethods = listOf("agents.list") }
            else -> error("Unexpected link")
        }
        return connect(link, flowCredentials)
    }

    @Test
    fun savedAccessRequiresExistingPersonalProofAndOneCurrentAgent() = runTest {
        val saved = Credentials()
        fun record(role: String = "operator", token: String = "fixture", scopes: List<String> = grant.granted) =
            OpenClawDeviceAuthEntry(token, role, scopes, 1)
        val entry = record()
        for (invalid in listOf(
            null,
            record(role = "node"),
            record(token = ""),
            record(scopes = listOf("operator.questions")),
            record(scopes = listOf("operator.read", "operator.read")),
            record(scopes = listOf("operator.read", "operator.pairing")),
        )) {
            saved.entry = invalid
            val link = Link()
            assertThat(runCatching { connect(link, saved).savedChatAccess() }.isFailure).isTrue()
            assertThat(link.methods).isEmpty()
            assertThat(link.enrollmentOpen).isNull()
        }
        for (link in listOf(
            Link(false),
            Link(),
            Link().apply { overrideScopes = JsonArray(listOf(JsonPrimitive("operator.questions"))) },
            Link().apply { extraMethods = listOf("agents.list"); listedAgents = listOf("one", "two") },
            Link().apply { extraMethods = listOf("agents.list"); listedAgents = listOf("bad id") },
        )) {
            saved.entry = entry
            assertThat(runCatching { connect(link, saved).savedChatAccess() }.isFailure).isTrue()
            assertThat(link.methods.first()).isEqualTo("connect")
            assertThat(link.enrollmentOpen).isNull()
            assertThat(link.closed).isTrue()
        }
        saved.entry = entry
        val live = Link().apply { extraMethods = listOf("agents.list") }
        val access = connect(live, saved).savedChatAccess()
        assertThat(access).isEqualTo(ChatAccess(target, grant.approvedLogin(), "main"))
        assertThat(live.methods).containsExactly("connect", "agents.list").inOrder()
        assertThat(live.enrollmentOpen).isNull()
        val changed = Link().apply { extraMethods = listOf("agents.list"); listedAgents = listOf("another") }
        val session = EnrollmentLink(target, registerChat = { error("Unexpected registration") }) { connect(changed, saved) }
        assertThat(runCatching { session.register(access.copy(target = target.copy(room = RoomId("!other:test")))) }.isFailure).isTrue()
        assertThat(changed.methods).isEmpty()
        assertThat(runCatching { session.register(access) }.isFailure).isTrue()
        assertThat(changed.methods).containsExactly("connect", "agents.list").inOrder()
    }

    @Test
    fun onlyRegisterTheSingleApprovedAgentOnTheBoundLogin() = runTest {
        val saved = Credentials().apply { entry = OpenClawDeviceAuthEntry("fixture", "operator", grant.granted, 1) }
        val checked = ChatAccess(target, grant.approvedLogin(), "main")
        val registered = mutableListOf<String>()
        var link = Link()
        val session = EnrollmentLink(target, registerChat = { registered.add(it) }) { connect(link, saved) }
        assertThat(runCatching { session.register(checked) }.isFailure).isTrue()
        assertThat(link.methods).containsExactly("connect")
        for (agents in listOf(emptyList(), listOf("foreign"), listOf("main", "foreign"), listOf("main", "main"))) {
            link = Link().apply { extraMethods = listOf("agents.list"); listedAgents = agents }
            assertThat(runCatching { session.register(checked) }.isFailure).isTrue()
            assertThat(link.methods).containsExactly("connect", "agents.list").inOrder()
        }
        assertThat(registered).isEmpty()
        link = Link().apply { extraMethods = listOf("agents.list") }
        session.register(checked)
        assertThat(registered).containsExactly("main")
    }

}

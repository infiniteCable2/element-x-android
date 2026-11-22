/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidAppLaunch
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolLauncherFactory
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AssistantNodePairing
import io.element.android.features.androidtoolbox.api.MatrixNodeCarrier
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthEntry
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentity
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentityStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceProof
import io.element.android.features.androidtoolbox.api.OpenClawDeviceTokenSlot
import io.element.android.features.androidtoolbox.api.OpenClawNodeBinding
import io.element.android.features.androidtoolbox.api.OpenClawNodeBindingStore
import io.element.android.features.androidtoolbox.impl.DefaultAndroidToolbox
import io.element.android.features.androidtoolbox.impl.GoogleMapsToolModule
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannel
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannelFactory
import io.element.android.libraries.matrix.api.device.EncryptedDeviceMessage
import io.element.android.libraries.matrix.api.device.MatrixDevicePeer
import io.element.android.libraries.matrix.api.room.JoinedRoom
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.tests.testutils.testCoroutineDispatchers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.util.Base64

class AssistantNodeCoordinatorTest {
    @Test
    fun `settings pairing stores the binding on the strict targeted channel without publishing a catalog`() = runTest {
        val fixture = Fixture(this)
        assertThat(fixture.status().pairing).isEqualTo(AssistantToolboxStatus.Pairing.Missing)
        val result = async { fixture.pair() }
        assertThat(result.await()).isEqualTo(AssistantNodePairing.Outcome.Paired)
        assertThat(fixture.gateway.catalogPublished.isCompleted).isFalse()
        assertThat(fixture.bindingSaved).isTrue()
        assertThat(fixture.actions).isEmpty()
        assertThat(fixture.gateway.closed).isTrue()
        assertThat(fixture.gateway.connectAuth!!.keys).containsExactly("bootstrapToken")
        assertThat(fixture.gateway.peer!!.requireVerified).isTrue()
        assertThat(fixture.gateway.peer!!.userId.value).isEqualTo(fixture.binding.peerUserId)
        assertThat(fixture.gateway.peer!!.deviceId.value).isEqualTo(fixture.binding.peerDeviceId)
        assertThat(fixture.status()).isEqualTo(AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved))
        assertThat(fixture.coordinator.observeStatus(fixture.chat.copy(roomId = RoomId("!other:example.org"))).first().pairing)
            .isEqualTo(AssistantToolboxStatus.Pairing.Missing)
    }

    @Test
    fun `gateway rejection keeps pairing saved and a successful redial restores the live link`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        fixture.gateway.rejectConnect = true
        fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true }
        assertThat(fixture.status()).isEqualTo(
            AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved, lastFailure = AssistantToolboxStatus.Failure.Rejected)
        )
        assertThat(fixture.deviceToken).isEqualTo("saved-device-token")

        val next = fixture.nextGateway()
        next.answerOpen = false
        val retry = launch { fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true } }
        next.opened.await()
        assertThat(fixture.status().connection).isEqualTo(AssistantToolboxStatus.Connection.Connecting)
        next.challenge()
        next.catalogPublished.await()
        runCurrent()
        assertThat(fixture.status()).isEqualTo(
            AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved, AssistantToolboxStatus.Connection.Connected)
        )
        retry.cancelAndJoin()
        assertThat(fixture.status()).isEqualTo(AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved))
    }

    @Test
    fun `ready call reconnect traverses carrier native catalog Maps and native result then revokes on call end`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        val running = backgroundScope.launch {
            fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> fixture.current }
        }
        withTimeout(5_000) { fixture.gateway.catalogPublished.await() }
        runCurrent()
        fixture.gateway.invocation()
        val result = withTimeout(5_000) { fixture.gateway.result.await() }
        assertThat(result["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(result["payload"]!!.jsonObject["status"]).isEqualTo(JsonPrimitive("submitted"))
        assertThat(fixture.actions.single().packageName).isEqualTo("com.google.android.apps.maps")
        assertThat(fixture.actions.single().uri).contains("Sample%20museum")
        assertThat(fixture.gateway.connectAuth!!.keys).containsExactly("deviceToken")
        fixture.current = false
        fixture.gateway.invocation(id = "after-call")
        withTimeout(5_000) { running.join() }
        assertThat(fixture.actions).hasSize(1)
        assertThat(fixture.gateway.closed).isTrue()
    }

    @Test
    fun `quick redial waits for the previous Node close and then publishes tools`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        val previous = fixture.gateway
        previous.blockClose = true
        val first = launch { fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true } }
        previous.catalogPublished.await()
        first.cancel()
        previous.closeRequested.await()

        val next = fixture.nextGateway()
        val second = launch { fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true } }
        try {
            runCurrent()
            assertThat(second.isActive).isTrue()
            assertThat(next.opened.isCompleted).isFalse()
            previous.allowClose.complete(Unit)
            first.join()
            next.catalogPublished.await()
            next.invocation()
            assertThat(next.result.await()["ok"]).isEqualTo(JsonPrimitive(true))
        } finally {
            previous.allowClose.complete(Unit)
            second.cancelAndJoin()
        }
    }

    @Test
    fun `native hello cannot escalate role and sequence gap cannot save pairing`() = runTest {
        for (invalidRole in listOf(true, false)) {
            val fixture = Fixture(this)
            fixture.gateway.operatorHello = invalidRole
            fixture.gateway.skipSequence = !invalidRole
            assertThat(fixture.pair()).isEqualTo(AssistantNodePairing.Outcome.Failed)
            assertThat(fixture.bindingSaved).isFalse()
            assertThat(fixture.actions).isEmpty()
        }
    }

    @Test
    fun `dismissal while waiting for challenge closes subscription and does not send bootstrap`() = runTest {
        val fixture = Fixture(this)
        fixture.gateway.answerOpen = false
        val pairing = launch { fixture.pair() }
        fixture.gateway.opened.await()
        pairing.cancelAndJoin()
        assertThat(fixture.gateway.connectAuth).isNull()
        assertThat(fixture.gateway.detached.isCompleted).isTrue()
        assertThat(fixture.gateway.closed).isTrue()
        assertThat(fixture.bindingSaved).isFalse()
    }

    @Test
    fun `missing or malformed original deadline closes the carrier without dispatching Maps`() = runTest {
        for (expires in listOf(null, Long.MAX_VALUE)) {
            val fixture = Fixture(this)
            fixture.bindingSaved = true
            fixture.deviceToken = "saved-device-token"
            fixture.gateway.expiresAtMs = expires
            val running = launch {
                fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> fixture.current }
            }
            fixture.gateway.catalogPublished.await()
            runCurrent()
            fixture.gateway.invocation()
            withTimeout(5_000) { running.join() }
            assertThat(fixture.actions).isEmpty()
            assertThat(fixture.gateway.closed).isTrue()
        }
    }

    @Test
    fun `expired invocation is rejected without closing the authenticated toolbox link`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        fixture.gateway.expiresAtMs = 1234
        val running = launch { fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true } }
        fixture.gateway.catalogPublished.await()
        fixture.gateway.invocation()
        assertThat(withTimeout(5_000) { fixture.gateway.result.await() }["ok"]).isEqualTo(JsonPrimitive(false))
        assertThat(fixture.actions).isEmpty()
        assertThat(fixture.status().connection).isEqualTo(AssistantToolboxStatus.Connection.Connected)
        running.cancelAndJoin()
    }

    @Test
    fun `deadline expiring during awaited grant resolution is checked again at actual Maps dispatch`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        val running = backgroundScope.launch {
            fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> fixture.current }
        }
        fixture.gateway.catalogPublished.await()
        runCurrent()
        fixture.selectionReadsBeforeExpiry = 1
        fixture.gateway.invocation()
        assertThat(fixture.gateway.result.await()["ok"]).isEqualTo(JsonPrimitive(false))
        assertThat(fixture.actions).isEmpty()
        running.cancelAndJoin()
    }

    @Test
    fun `hidden surface and revoked Maps grant prevent side effects on authenticated link`() = runTest {
        for (hide in listOf(true, false)) {
            val fixture = Fixture(this)
            fixture.bindingSaved = true
            fixture.deviceToken = "saved-device-token"
            val running = backgroundScope.launch {
                fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> fixture.current }
            }
            fixture.gateway.catalogPublished.await()
            runCurrent()
            if (hide) fixture.visible = false else fixture.mapsEnabled = false
            fixture.gateway.invocation()
            assertThat(fixture.gateway.result.await()["ok"]).isEqualTo(JsonPrimitive(false))
            assertThat(fixture.actions).isEmpty()
            running.cancelAndJoin()
        }
    }

    @Test
    fun `location requires a visible unlocked assistant over Element or another app and is excluded on the lock screen`() = runTest {
        for (display in LocationDisplay.entries) {
            val fixture = Fixture(this)
            fixture.bindingSaved = true
            fixture.deviceToken = "saved-device-token"
            fixture.locationEnabled = true
            fixture.visible = display != LocationDisplay.Hidden
            if (display == LocationDisplay.OtherApp) fixture.showReplacementSurface()
            val locked = display == LocationDisplay.LockScreen
            val running = backgroundScope.launch {
                fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId, lockscreenNavigationOnly = locked) { _, _ -> true }
            }
            withTimeout(5_000) { fixture.gateway.catalogPublished.await() }
            val announced = checkNotNull(fixture.gateway.announcedCommands).contains(JsonPrimitive("location.get"))
            assertThat(announced).isEqualTo(!locked)
            fixture.gateway.invocation(command = "location.get", params = "{}")
            val response = withTimeout(5_000) { fixture.gateway.result.await() }
            val expectedError = when (display) {
                LocationDisplay.Hidden -> "DEVICE_INACTIVE"
                LocationDisplay.LockScreen -> "NOT_AUTHORIZED"
                LocationDisplay.Element, LocationDisplay.OtherApp -> null
            }
            assertThat(response["ok"]).isEqualTo(JsonPrimitive(expectedError == null))
            assertThat(response["error"]?.jsonObject?.get("code")).isEqualTo(expectedError?.let { JsonPrimitive(it) })
            assertThat(fixture.locationReads).isEqualTo(if (expectedError == null) 1 else 0)
            running.cancelAndJoin()
        }
    }

    private enum class LocationDisplay { Element, OtherApp, Hidden, LockScreen }

    private class Fixture(private val scope: TestScope) {
        val binding = OpenClawNodeBinding("@sample:example.org", "!sample:example.org", "@assistant:example.org", "SAMPLEDEVICE")
        val chat = AssistantChat(SessionId(binding.sessionId), RoomId(binding.roomId), voiceEnabled = true)
        var bindingSaved = false
        var deviceToken: String? = null
        var current = true
        var visible = true
        var mapsEnabled = true
        var locationEnabled = false
        var locationReads = 0
        var elapsed = 0L
        var selectionReadsBeforeExpiry: Int? = null
        val actions = mutableListOf<AndroidAppLaunch>()
        var gateway = Gateway()
            private set

        fun nextGateway(): Gateway = Gateway().also { gateway = it }
        private val room = mockk<JoinedRoom>(relaxed = true) {
            every { identityStateChangesFlow } returns emptyFlow()
        }
        private val client = mockk<MatrixClient> {
            coEvery { getJoinedRoom(RoomId(binding.roomId)) } returns room
        }
        private val peers = mockk<AssistantNodePeerResolver> {
            coEvery { resolve(binding.sessionId, binding.roomId, binding.peerDeviceId) } answers {
                selectionReadsBeforeExpiry?.let {
                    if (it == 0) {
                        elapsed = 60_000
                        selectionReadsBeforeExpiry = null
                    } else {
                        selectionReadsBeforeExpiry = it - 1
                    }
                }
                if (!current) {
                    null
                } else {
                    AssistantChat(
                    SessionId(binding.sessionId),
                    RoomId(binding.roomId),
                    voiceEnabled = true,
                    toolCapabilities = buildSet {
                        if (mapsEnabled) add("maps")
                        if (locationEnabled) addAll(listOf("location", "location.get"))
                    },
                ) to binding
                }
            }
        }
        private val identities = object : OpenClawDeviceIdentityStore {
            override suspend fun loadOrCreate() = Result.success(OpenClawDeviceIdentity("sample-node", "sample-key"))
            override suspend fun signV3(claim: OpenClawDeviceAuthClaim) = Result.success(
                OpenClawDeviceProof("sample-node", "sample-key", "sample-proof", claim.signedAtMs, claim.nonce)
            )
        }
        private val tokens = object : OpenClawDeviceAuthStore {
            override suspend fun loadEntry(slot: OpenClawDeviceTokenSlot) = Result.success(
                deviceToken?.let { OpenClawDeviceAuthEntry(it, "node", emptyList(), 1) }
            )
            override suspend fun saveToken(slot: OpenClawDeviceTokenSlot, token: String, scopes: List<String>, replacesStoredToken: String?): Result<Boolean> {
                check(slot.gatewayId == binding.gatewayId && slot.role == "node" && scopes.isEmpty())
                deviceToken = token
                return Result.success(true)
            }
            override suspend fun clearToken(slot: OpenClawDeviceTokenSlot, onlyIfToken: String?) = Result.success(false)
        }
        private val store = object : OpenClawNodeBindingStore {
            override suspend fun load() = Result.success(binding.takeIf { bindingSaved })
            override suspend fun save(binding: OpenClawNodeBinding): Result<Unit> {
                check(binding == this@Fixture.binding)
                bindingSaved = true
                return Result.success(Unit)
            }
        }
        private val surface = AssistantToolSurface(AndroidToolLauncherFactory { isVisible ->
            object : AndroidToolLauncher {
                override fun isInteractive() = isVisible()
                override fun isAppAvailable(packageName: String) = packageName == "com.google.android.apps.maps"
                override fun submit(action: AndroidAppLaunch): AndroidToolResult {
                    check(isInteractive())
                    actions.add(action)
                    return AndroidToolResult.Success(buildJsonObject { put("status", "submitted") })
                }
            }
        }).apply { bind(this) { visible } }

        fun showReplacementSurface() = surface.bind(Any()) { visible }

        private val location = object : AndroidToolModule {
            override val capability = "location"
            override val definitions = listOf(AndroidToolDefinition("location.get", "Read location once", JsonObject(emptyMap())))
            override fun isAvailable(launcher: AndroidToolLauncher) = true

            override suspend fun execute(
                command: String,
                params: JsonObject,
                launcher: AndroidToolLauncher,
                grants: suspend () -> Set<String>,
            ): AndroidToolResult {
                locationReads++
                return AndroidToolResult.Success(JsonObject(emptyMap()))
            }
        }

        val coordinator = AssistantNodeCoordinator(
            peers,
            mockk<MatrixClientProvider> { coEvery { getOrRestore(SessionId(binding.sessionId)) } returns Result.success(client) },
            EncryptedDeviceChannelFactory { _, peer, types ->
                check(types == setOf(MatrixNodeCarrier.EVENT_TYPE))
                gateway.peer = peer
                gateway
            },
            identities,
            tokens,
            store,
            DefaultAndroidToolbox(setOf(GoogleMapsToolModule(), location), scope.testCoroutineDispatchers()),
            surface,
            mockk<AssistantNodeClock> { every { elapsedRealtimeMs() } answers { maxOf(scope.testScheduler.currentTime, elapsed) } },
            mockk(),
        )

        suspend fun status() = coordinator.observeStatus(chat).first()

        suspend fun pair(): AssistantNodePairing.Outcome {
            val code = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"url":"wss://example.org","bootstrapToken":"synthetic-bootstrap"}""".toByteArray()
            )
            return coordinator.pair(binding.sessionId, binding.roomId, binding.peerDeviceId, code)
        }
    }

    private class Gateway : EncryptedDeviceChannel {
        var peer: MatrixDevicePeer? = null
        var connectAuth: JsonObject? = null
        var announcedCommands: JsonArray? = null
        var rejectConnect = false
        var operatorHello = false
        var skipSequence = false
        var answerOpen = true
        var closed = false
        var blockClose = false
        var expiresAtMs: Long? = 60_000L
        override val isActive: Boolean get() = !closed && !detached.isCompleted
        val opened = CompletableDeferred<Unit>()
        val catalogPublished = CompletableDeferred<Unit>()
        val result = CompletableDeferred<JsonObject>()
        val detached = CompletableDeferred<Unit>()
        val closeRequested = CompletableDeferred<Unit>()
        val allowClose = CompletableDeferred<Unit>()
        private val subscribed = CompletableDeferred<Unit>()
        private val input = Channel<EncryptedDeviceMessage>(64)
        private var envelope: JsonObject? = null
        private var seq = 0L
        override val messages: Flow<EncryptedDeviceMessage> = flow {
            subscribed.complete(Unit)
            try {
                for (message in input) emit(message)
            } finally {
                detached.complete(Unit)
            }
        }

        override suspend fun awaitReady() = subscribed.await()

        override suspend fun send(eventType: String, contentJson: String): Result<Unit> {
            check(subscribed.isCompleted && eventType == MatrixNodeCarrier.EVENT_TYPE)
            val value = Json.parseToJsonElement(contentJson) as JsonObject
            when (value["kind"]) {
                JsonPrimitive("open") -> {
                    envelope = value
                    opened.complete(Unit)
                    if (answerOpen) challenge()
                }
                JsonPrimitive("close") -> {
                    yield()
                    check(isActive) { "SDK receive flow has already closed" }
                    closeRequested.complete(Unit)
                    if (blockClose) allowClose.await()
                    closed = true
                }
                JsonPrimitive("frame") -> {
                    val native = value["frame"]!!.jsonObject
                    when (native["method"]) {
                        JsonPrimitive("connect") -> {
                            val params = native["params"]!!.jsonObject
                            check(params["client"]!!.jsonObject["id"] == JsonPrimitive("node-host") && params["caps"] == null)
                            connectAuth = params["auth"]!!.jsonObject
                            announcedCommands = params["commands"] as JsonArray
                            if (skipSequence) seq++
                            ack(native, buildJsonObject {
                                put("type", "hello-ok")
                                put("protocol", 4)
                                if (connectAuth!!.containsKey("bootstrapToken")) {
                                    put("features", Json.parseToJsonElement("""{"methods":[],"events":[]}"""))
                                }
                                put("auth", buildJsonObject {
                                    put("role", if (operatorHello) "operator" else "node")
                                    put("scopes", Json.parseToJsonElement("[]"))
                                    put("deviceToken", "synthetic-device-token")
                                })
                            }, ok = !rejectConnect)
                        }
                        JsonPrimitive("node.pluginTools.update") -> {
                            check(connectAuth!!.containsKey("deviceToken"))
                            ack(native, JsonObject(emptyMap()))
                            catalogPublished.complete(Unit)
                        }
                        JsonPrimitive("node.invoke.result") -> {
                            result.complete(native["params"]!!.jsonObject)
                            ack(native, JsonObject(emptyMap()))
                        }
                        else -> Unit
                    }
                }
                else -> Unit
            }
            return Result.success(Unit)
        }

        suspend fun invocation(
            id: String = "sample-invoke",
            command: String = "maps.search",
            params: String = """{"query":"Sample museum"}""",
        ) = frame(buildJsonObject {
            put("type", "event")
            put("event", "node.invoke.request")
            put("payload", buildJsonObject {
                put("id", id)
                put("nodeId", "sample-node")
                put("command", command)
                put("paramsJSON", params)
            })
        })

        suspend fun challenge() = frame(buildJsonObject {
            put("type", "event")
            put("event", "connect.challenge")
            put("payload", buildJsonObject {
                put("nonce", "sample-nonce")
                put("ts", 1234)
            })
        })

        private suspend fun ack(request: JsonObject, payload: JsonObject, ok: Boolean = true) = frame(buildJsonObject {
            put("type", "res")
            put("id", checkNotNull(request["id"]))
            put("ok", ok)
            put("payload", payload)
        })

        private suspend fun frame(value: JsonObject) {
            val base = checkNotNull(envelope)
            val expiry = if (value["event"] == JsonPrimitive("node.invoke.request")) {
                expiresAtMs?.let { mapOf("expires_at_ms" to JsonPrimitive(it)) }.orEmpty()
            } else {
                emptyMap()
            }
            val content = JsonObject(base + mapOf("kind" to JsonPrimitive("frame"), "seq" to JsonPrimitive(seq++), "frame" to value) + expiry)
            input.send(EncryptedDeviceMessage(MatrixNodeCarrier.EVENT_TYPE, content.toString()))
        }
    }
}

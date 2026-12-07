/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AndroidToolSession
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthEntry
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentity
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentityStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceProof
import io.element.android.features.androidtoolbox.api.OpenClawDeviceTokenSlot
import io.element.android.features.androidtoolbox.api.OpenClawInvokeDeadline
import io.element.android.features.androidtoolbox.api.OpenClawNodeConnection
import io.element.android.features.androidtoolbox.api.OpenClawNodeSetup
import io.element.android.features.androidtoolbox.api.OpenClawNodeTools
import io.element.android.features.androidtoolbox.test.RecordingAndroidToolLauncher
import io.element.android.tests.testutils.testCoroutineDispatchers
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import org.junit.Test
import java.util.Base64

class OpenClawNodeConnectionTest {
    @Test
    fun `unpinned bootstrap saves grant and binding without sending another RPC or accepting tools`() = runTest {
        val fixture = Fixture(this)
        val node = fixture.node(setup = true)
        assertThat(fixture.sent).isEmpty()
        assertThat(fixture.store.reads).isEqualTo(0)
        node.receive(challenge())
        val connect = fixture.sent.single().params()
        assertThat(connect["role"]).isEqualTo(JsonPrimitive("node"))
        assertThat(connect["scopes"].toString()).isEqualTo("[]")
        assertThat(connect["caps"]).isNull()
        assertThat(connect["client"]!!.jsonObject["id"]).isEqualTo(JsonPrimitive("node-host"))
        assertThat(fixture.claim!!.clientId).isEqualTo("node-host")
        assertThat(connect["minProtocol"]).isEqualTo(JsonPrimitive(4))
        assertThat(connect["auth"]?.jsonObject?.keys).containsExactly("bootstrapToken")
        assertThat(fixture.claim!!.token).isEqualTo("synthetic-bootstrap")
        assertThat(fixture.claim!!.signedAtMs).isEqualTo(1234)
        assertThat(fixture.claim!!.nonce).isEqualTo("challenge-nonce")
        assertThat(fixture.paired).isFalse()
        node.receive(fixture.response(hello(bootstrap = true)))
        assertThat(fixture.store.entry!!.token).isEqualTo("synthetic-device-token")
        assertThat(fixture.sent).hasSize(1)
        assertThat(fixture.paired).isTrue()
        assertThat(node.phase.value).isEqualTo(OpenClawNodeConnection.Phase.Ready)
        assertThat(runCatching { node.receive(invocation(), validDeadline()) }.isFailure).isTrue()
        assertThat(fixture.launcher.submissions).isEmpty()
        assertThat(fixture.sent).hasSize(1)
    }

    @Test
    fun `pinned reconnect reports an early invocation as not ready and can still finish publishing`() = runTest {
        val fixture = Fixture(this)
        fixture.store.entry = savedGrant()
        val node = fixture.node(setup = false)
        node.receive(challenge())
        node.receive(fixture.response(hello()))
        assertThat(node.phase.value).isEqualTo(OpenClawNodeConnection.Phase.PublishingTools)
        assertThat(node.acceptsInvocations).isFalse()
        val catalogRequest = fixture.sent.last()
        assertThat(catalogRequest["method"]).isEqualTo(JsonPrimitive("node.pluginTools.update"))
        node.receive(invocation(), validDeadline())
        val reply = fixture.sent.last()
        assertThat(reply["method"]).isEqualTo(JsonPrimitive("node.invoke.result"))
        assertThat(reply.params()["id"]).isEqualTo(JsonPrimitive("invoke-1"))
        assertThat(reply.params()["nodeId"]).isEqualTo(JsonPrimitive("sample-node"))
        assertThat(reply.params()["ok"]).isEqualTo(JsonPrimitive(false))
        assertThat(reply.params()["payload"]).isNull()
        assertThat(reply.params()["error"]?.jsonObject?.get("code")).isEqualTo(JsonPrimitive("NODE_NOT_READY"))
        assertThat(fixture.launcher.submissions).isEmpty()
        node.receive(fixture.response(json("{}"), ok = false))
        assertThat(node.phase.value).isEqualTo(OpenClawNodeConnection.Phase.PublishingTools)
        node.receive(fixture.response(json("{}"), request = catalogRequest))
        assertThat(fixture.paired).isFalse()
        assertThat(node.phase.value).isEqualTo(OpenClawNodeConnection.Phase.Ready)
        assertThat(node.acceptsInvocations).isTrue()
        node.receive(invocation(), validDeadline())
        assertThat(fixture.launcher.submissions).hasSize(1)
        assertThat(fixture.sent.last()["method"]).isEqualTo(JsonPrimitive("node.invoke.result"))
        assertThat(fixture.sent.last().params()["id"]).isEqualTo(JsonPrimitive("invoke-1"))
        assertThat(fixture.sent.last().params()["ok"]).isEqualTo(JsonPrimitive(true))
    }

    @Test
    fun `a late verified WLAN needs one new handshake and later pauses can update the announced catalog`() = runTest {
        val fixture = Fixture(this)
        fixture.store.entry = savedGrant()
        fixture.grantChargerActions = true
        val first = fixture.node(setup = false)
        first.receive(challenge())
        val networkCommands = listOf(
            AndroidToolCapabilities.NETWORK_DEVICE_READ_V2,
            AndroidToolCapabilities.NETWORK_DEVICE_HISTORY,
            AndroidToolCapabilities.NETWORK_DEVICE_STOP,
        ).map(::JsonPrimitive)
        assertThat(fixture.sent.last().params().getValue("commands").jsonArray).containsNoneIn(networkCommands)
        first.receive(fixture.response(hello()))
        first.receive(fixture.response(json("{}")))
        fixture.wifiReady = true
        assertThat(runCatching { first.refreshNetworkTool() }.exceptionOrNull())
            .isInstanceOf(OpenClawNodeConnection.NetworkToolRequiresReconnect::class.java)
        first.close()

        val second = fixture.node(setup = false)
        second.receive(challenge())
        assertThat(fixture.sent.last().params().getValue("commands").jsonArray).containsAtLeastElementsIn(networkCommands)
        second.receive(fixture.response(hello()))
        val firstCatalogRequest = fixture.sent.last()
        second.receive(fixture.response(json("{}")))
        assertThat(second.acceptsInvocations).isTrue()
        fixture.wifiReady = false
        second.refreshNetworkTool()
        assertThat(second.acceptsInvocations).isTrue()
        val withdrawalRequest = fixture.sent.last()
        val tools = withdrawalRequest.params().getValue("tools").jsonArray
        assertThat(tools.map { it.jsonObject["command"] }).containsNoneIn(networkCommands)
        second.receive(invocation("during-withdrawal"), validDeadline())
        assertThat(fixture.sent.last().params()["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(fixture.launcher.submissions).hasSize(1)
        fixture.wifiReady = true
        val sentCount = fixture.sent.size
        repeat(3) {
            fixture.elapsedMs += 1_000L
            second.refreshNetworkTool()
        }
        second.receive(fixture.response(json("{}"), request = firstCatalogRequest))
        second.refreshNetworkTool()
        assertThat(fixture.sent).hasSize(sentCount)

        second.receive(fixture.response(json("{}"), request = withdrawalRequest))
        second.refreshNetworkTool()
        assertThat(fixture.sent).hasSize(sentCount + 1)
        assertThat(fixture.sent.last().params().getValue("tools").jsonArray.map { it.jsonObject["command"] }).containsAtLeastElementsIn(networkCommands)
        second.receive(fixture.response(json("{}")))
        second.refreshNetworkTool()
        assertThat(second.acceptsInvocations).isTrue()
        assertThat(fixture.sent).hasSize(sentCount + 1)
        second.receive(invocation(), validDeadline())
        assertThat(fixture.launcher.submissions).hasSize(2)
    }

    @Test
    fun `profile link keeps phone actions usable while approved WLAN adds and withdraws LAN tools`() = runTest {
        val fixture = Fixture(this)
        fixture.store.entry = savedGrant()
        val reserved = setOf(
            AndroidToolCapabilities.NETWORK_DEVICE_READ,
            AndroidToolCapabilities.NETWORK_DEVICE_READ_V2,
            AndroidToolCapabilities.NETWORK_DEVICE_HISTORY,
        )
        val node = fixture.node(setup = false, configuredNetwork = reserved)
        val charger = AndroidToolCapabilities.NETWORK_DEVICE_READ_V2
        val deadline = validDeadline()
        fun lastCatalogCommands() = fixture.sent.last().params().getValue("tools").jsonArray.map { it.jsonObject["command"] }
        suspend fun chargerIsUnavailable(id: String) {
            node.receive(invocation(id, charger), deadline)
            assertThat(fixture.sent.last().params()["error"]?.jsonObject?.get("code")).isEqualTo(JsonPrimitive("NODE_NOT_READY"))
        }

        node.receive(challenge())
        assertThat(fixture.sent.single().params().getValue("commands").jsonArray).containsAtLeastElementsIn(reserved.map(::JsonPrimitive))
        node.receive(fixture.response(hello()))
        assertThat(lastCatalogCommands()).doesNotContain(JsonPrimitive(charger))
        node.receive(fixture.response(json("{}")))
        chargerIsUnavailable("mobile")

        fixture.wifiReady = true
        node.refreshNetworkTool()
        val added = fixture.sent.last()
        assertThat(lastCatalogCommands()).contains(JsonPrimitive(charger))
        assertThat(node.acceptsInvocations).isTrue()
        chargerIsUnavailable("awaiting-addition")
        node.receive(invocation("while-joining-wlan"), deadline)
        assertThat(fixture.sent.last().params()["ok"]).isEqualTo(JsonPrimitive(true))
        node.receive(fixture.response(json("{}"), request = added))

        fixture.wifiReady = false
        node.refreshNetworkTool()
        val withdrawn = fixture.sent.last()
        assertThat(lastCatalogCommands()).doesNotContain(JsonPrimitive(charger))
        chargerIsUnavailable("awaiting-withdrawal")
        node.receive(invocation("while-leaving-wlan"), deadline)
        assertThat(fixture.sent.last().params()["ok"]).isEqualTo(JsonPrimitive(true))
        node.receive(fixture.response(json("{}"), request = withdrawn))
        assertThat(fixture.sent.count { it["method"] == JsonPrimitive("connect") }).isEqualTo(1)
        assertThat(fixture.launcher.submissions).hasSize(2)
    }

    @Test
    fun `a catalog refresh with no acknowledgement times out without sending again`() = runTest {
        val fixture = Fixture(this)
        fixture.store.entry = savedGrant()
        fixture.wifiReady = true
        val node = fixture.node(setup = false)
        node.receive(challenge())
        node.receive(fixture.response(hello()))
        node.receive(fixture.response(json("{}")))
        fixture.wifiReady = false
        node.refreshNetworkTool()
        val sentCount = fixture.sent.size

        fixture.elapsedMs = 29_000L
        node.refreshNetworkTool()
        fixture.elapsedMs = 30_000L
        assertThat(runCatching { node.refreshNetworkTool() }.exceptionOrNull())
            .isInstanceOf(OpenClawNodeConnection.CatalogUpdateTimedOut::class.java)
        assertThat(fixture.sent).hasSize(sentCount)
    }

    @Test
    fun `the native catalog exposes history with the status grant and withdraws them together`() = runTest {
        val fixture = Fixture(this)
        fixture.store.entry = savedGrant()
        fixture.wifiReady = true
        val node = fixture.node(setup = false)
        val read = JsonPrimitive(AndroidToolCapabilities.NETWORK_DEVICE_READ_V2)
        val history = JsonPrimitive(AndroidToolCapabilities.NETWORK_DEVICE_HISTORY)
        val stop = JsonPrimitive(AndroidToolCapabilities.NETWORK_DEVICE_STOP)

        node.receive(challenge())
        val commands = fixture.sent.last().params().getValue("commands").jsonArray
        assertThat(commands).containsAtLeast(read, history)
        assertThat(commands).doesNotContain(stop)
        node.receive(fixture.response(hello()))
        node.receive(fixture.response(json("{}")))

        fixture.disableChargerStatus = true
        node.refreshNetworkTool()
        val published = fixture.sent.last().params().getValue("tools").jsonArray.map { it.jsonObject["command"] }
        assertThat(published).containsNoneOf(read, history, stop)
        assertThat(published).contains(JsonPrimitive(AndroidToolCapabilities.NETWORK_DEVICE_READ))
    }

    @Test
    fun `private result is checked after peer validation and replay never returns the reading`() = runTest {
        val fixture = Fixture(this)
        fixture.store.entry = savedGrant()
        val node = fixture.node(setup = false)
        node.receive(challenge())
        node.receive(fixture.response(hello()))
        node.receive(fixture.response(json("{}")))
        var allowDisclosure = true
        fixture.launcher.result = AndroidToolResult.Success(json("""{"sample":"private"}""")) { allowDisclosure }
        fixture.beforePeerCheck = { if (fixture.launcher.submissions.isNotEmpty()) allowDisclosure = false }

        node.receive(invocation(), validDeadline())
        val revoked = fixture.sent.last().params()
        assertThat(revoked["payload"]).isNull()
        assertThat(revoked["error"]?.jsonObject?.get("code")).isEqualTo(JsonPrimitive("NOT_AUTHORIZED"))

        fixture.beforePeerCheck = {}
        allowDisclosure = true
        node.receive(invocation(), validDeadline())
        val replay = fixture.sent.last().params()
        assertThat(replay["payload"]).isNull()
        assertThat(replay["error"]?.jsonObject?.get("code")).isEqualTo(JsonPrimitive("NOT_AVAILABLE"))
        assertThat(fixture.launcher.submissions).hasSize(1)
    }

    @Test
    fun `expired authenticated invocation does not execute and leaves the node ready`() = runTest {
        val fixture = Fixture(this)
        fixture.store.entry = savedGrant()
        val node = fixture.node(setup = false)
        node.receive(challenge())
        node.receive(fixture.response(hello()))
        node.receive(fixture.response(json("{}")))
        assertThat(runCatching { node.receive(invocation()) }.isFailure).isTrue()
        node.receive(invocation("expired"), OpenClawInvokeDeadline(1) { 1 })
        assertThat(fixture.sent.last().params()["error"]!!.jsonObject["code"]).isEqualTo(JsonPrimitive("DEADLINE_EXPIRED"))
        assertThat(fixture.launcher.submissions).isEmpty()
        assertThat(node.phase.value).isEqualTo(OpenClawNodeConnection.Phase.Ready)
        node.receive(invocation(), validDeadline())
        assertThat(fixture.launcher.submissions).hasSize(1)
    }

    @Test
    fun `reconnect uses deviceToken only and signs the exact same token`() = runTest {
        val fixture = Fixture(this)
        fixture.store.entry = savedGrant()
        fixture.node(setup = false).receive(challenge())
        assertThat(fixture.sent.single().params()["caps"]).isNull()
        val auth = fixture.sent.single().params()["auth"]!!.jsonObject
        assertThat(auth.keys).containsExactly("deviceToken")
        assertThat(auth["deviceToken"]).isEqualTo(JsonPrimitive("saved-device-token"))
        assertThat(fixture.claim!!.token).isEqualTo("saved-device-token")
    }

    @Test
    fun `explicit setup cannot silently fall back to stored grant and no grant no reconnect`() = runTest {
        val fixture = Fixture(this)
        fixture.store.entry = OpenClawDeviceAuthEntry("old-grant", "node", emptyList(), 1)
        val node = fixture.node(setup = true)
        node.receive(challenge())
        assertThat(fixture.claim!!.token).isEqualTo("synthetic-bootstrap")
        assertThat(runCatching { node.receive(fixture.response(json("{}"), ok = false)) }.isFailure).isTrue()
        assertThat(fixture.sent).hasSize(1)
        assertThat(fixture.store.entry!!.token).isEqualTo("old-grant")
        val empty = Fixture(this)
        assertThat(runCatching { empty.node(setup = false).receive(challenge()) }.isFailure).isTrue()
        assertThat(empty.sent).isEmpty()
    }

    @Test
    fun `wake state is negotiated and reported only after catalog acknowledgement`() = runTest {
        val fixture = Fixture(this)
        fixture.store.entry = savedGrant()
        val node = fixture.node(setup = false)
        val challenge = json("""{"type":"event","event":"connect.challenge","payload":{"nonce":"challenge-nonce","ts":1234,"matrixNodeWakeState":true}}""")
        node.receive(challenge)
        val connect = fixture.sent.single()
        assertThat(connect.params()["caps"]!!.jsonArray).containsExactly(JsonPrimitive("matrix.nodeWake.v1"))
        node.reportWakeState(false, "wake-1", 119_000)
        assertThat(fixture.sent).hasSize(1)
        node.receive(fixture.response(hello()))
        val catalog = fixture.sent.last()
        node.reportWakeState(true)
        assertThat(fixture.sent.last()).isEqualTo(catalog)
        node.receive(fixture.response(json("{}")))
        node.reportWakeState(false, "wake-1", 110_000)
        val report = fixture.sent.last()
        assertThat(report["method"]).isEqualTo(JsonPrimitive("node.event"))
        assertThat(report.params()["event"]).isEqualTo(JsonPrimitive("matrix.nodeWake.state"))
        assertThat(report.params()["payloadJSON"]).isEqualTo(JsonPrimitive("""{"foreground":false,"wakeEventId":"wake-1","remainingMs":110000}"""))
        node.reportWakeState(true)
        assertThat(fixture.sent.last().params()["payloadJSON"]).isEqualTo(JsonPrimitive("""{"foreground":true}"""))
    }

    @Test
    fun `wrong authority or failed durable write cannot pair and a rejected catalog cannot become ready`() = runTest {
        val invalid = listOf(
            hello().toString().replace("\"node\"", "\"operator\""),
            hello().toString().replace("\"scopes\":[]", "\"scopes\":[\"operator.admin\"]"),
            hello().toString().replace("\"protocol\":4", "\"protocol\":3"),
            """{"type":"hello-ok","protocol":4,"auth":{"role":"node","scopes":[]}}""",
        )
        invalid.forEach {
            val fixture = Fixture(this)
            val node = fixture.node(true)
            node.receive(challenge())
            assertThat(runCatching { node.receive(fixture.response(json(it))) }.isFailure).isTrue()
            assertThat(fixture.store.entry).isNull()
            assertThat(fixture.paired).isFalse()
        }
        val fixture = Fixture(this)
        fixture.store.failWrite = true
        val node = fixture.node(true)
        node.receive(challenge())
        assertThat(runCatching { node.receive(fixture.response(hello())) }.isFailure).isTrue()
        assertThat(fixture.paired).isFalse()
        assertThat(fixture.sent).hasSize(1)
        val rejectedCatalog = Fixture(this)
        rejectedCatalog.store.entry = savedGrant()
        val other = rejectedCatalog.node(false)
        other.receive(challenge())
        other.receive(rejectedCatalog.response(hello()))
        assertThat(runCatching { other.receive(rejectedCatalog.response(json("{}"), ok = false)) }.isFailure).isTrue()
        assertThat(rejectedCatalog.paired).isFalse()
        assertThat(other.phase.value).isEqualTo(OpenClawNodeConnection.Phase.PublishingTools)
    }

    @Test
    fun `binding invalidation while signing cannot send credentials and invocation before ready cannot launch`() = runTest {
        val fixture = Fixture(this)
        fixture.afterSign = { fixture.current = false }
        assertThat(runCatching { fixture.node(true).receive(challenge()) }.isFailure).isTrue()
        assertThat(fixture.sent).isEmpty()
        val other = Fixture(this)
        val node = other.node(true)
        val invocation = json("""{"type":"event","event":"node.invoke.request","payload":{}}""")
        assertThat(runCatching { node.receive(invocation) }.isFailure).isTrue()
        assertThat(other.launcher.submissions).isEmpty()
        node.close()
        assertThat(runCatching { node.receive(challenge()) }.isFailure).isTrue()
        assertThat(other.store.reads).isEqualTo(0)
    }

    private class Fixture(private val scope: TestScope) {
        val sent = mutableListOf<JsonObject>()
        val store = AuthStore()
        val launcher = RecordingAndroidToolLauncher()
        var paired = false
        var current = true
        var elapsedMs = 0L
        var wifiReady = false
        var grantChargerActions = false
        var disableChargerStatus = false
        var claim: OpenClawDeviceAuthClaim? = null
        var afterSign: () -> Unit = {}
        var beforePeerCheck: () -> Unit = {}
        private val identities = object : OpenClawDeviceIdentityStore {
            override suspend fun loadOrCreate() = Result.success(OpenClawDeviceIdentity("sample-node", "sample-public-key"))
            override suspend fun signV3(claim: OpenClawDeviceAuthClaim): Result<OpenClawDeviceProof> {
                this@Fixture.claim = claim
                afterSign()
                return Result.success(OpenClawDeviceProof("sample-node", "sample-public-key", "sample-signature", claim.signedAtMs, claim.nonce))
            }
        }

        fun node(setup: Boolean, configuredNetwork: Set<String> = emptySet()): OpenClawNodeConnection {
            val code = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"url":"wss://example.org","bootstrapToken":"synthetic-bootstrap"}""".toByteArray()
            )
            return OpenClawNodeConnection("sample-gateway", "test", identities, store, { id ->
                val network = mockk<GoEChargerNetwork> {
                    every { availabilityFailure() } answers { if (wifiReady) null else goEFailure(AndroidToolResult.Reason.GO_E_WIFI_UNAVAILABLE) }
                }
                val modules = setOf(GoogleMapsToolModule(), GoEChargerToolModule(network, mockk()))
                OpenClawNodeTools(id, AndroidToolSession(DefaultAndroidToolbox(modules, scope.testCoroutineDispatchers()), launcher) {
                    if (!current) emptySet() else buildSet {
                        add("maps")
                        add(AndroidToolCapabilities.NETWORK)
                        if (grantChargerActions) add(AndroidToolCapabilities.NETWORK_DEVICE_STOP)
                        if (disableChargerStatus) add("${AndroidToolCapabilities.NETWORK_DEVICE_READ_V2}.disabled")
                    }
                })
            }, if (setup) OpenClawNodeSetup.parse(code).getOrThrow() else null, {
                beforePeerCheck()
                current
            }, { sent.add(it) }, { elapsedMs }, {
                check(store.entry?.token == "synthetic-device-token")
                paired = true
            }, renewReadLink = configuredNetwork.isNotEmpty(), configuredNetworkCommands = { configuredNetwork })
        }

        fun response(payload: JsonObject, ok: Boolean = true, request: JsonObject = sent.last()) = buildJsonObject {
            put("type", "res")
            put("id", checkNotNull(request["id"]))
            put("ok", ok)
            put("payload", payload)
        }
    }

    private class AuthStore : OpenClawDeviceAuthStore {
        var entry: OpenClawDeviceAuthEntry? = null
        var reads = 0
        var failWrite = false
        override suspend fun loadEntry(slot: OpenClawDeviceTokenSlot): Result<OpenClawDeviceAuthEntry?> {
            reads++
            return Result.success(entry)
        }

        override suspend fun saveToken(slot: OpenClawDeviceTokenSlot, token: String, scopes: List<String>, replacesStoredToken: String?): Result<Boolean> {
            if (failWrite) return Result.failure(IllegalStateException("Test write failure."))
            if (entry?.token != replacesStoredToken) return Result.success(false)
            entry = OpenClawDeviceAuthEntry(token, slot.role, scopes, 1)
            return Result.success(true)
        }

        override suspend fun clearToken(slot: OpenClawDeviceTokenSlot, onlyIfToken: String?) = Result.success(false)
    }

    companion object {
        private fun json(value: String) = Json.parseToJsonElement(value) as JsonObject
        private fun challenge() = json("""{"type":"event","event":"connect.challenge","payload":{"nonce":"challenge-nonce","ts":1234}}""")
        private fun hello(bootstrap: Boolean = false) = buildJsonObject {
            put("type", "hello-ok")
            put("protocol", 4)
            if (bootstrap) put("features", json("""{"methods":[],"events":[]}"""))
            put("auth", json("""{"role":"node","scopes":[],"deviceToken":"synthetic-device-token"}"""))
        }
        private fun savedGrant() = OpenClawDeviceAuthEntry("saved-device-token", "node", emptyList(), 1)
        private fun validDeadline() = OpenClawInvokeDeadline(10_000) { 1234 }
        private fun invocation(id: String = "invoke-1", command: String = "maps.search") = buildJsonObject {
            put("type", "event")
            put("event", "node.invoke.request")
            put("payload", buildJsonObject {
                put("id", id)
                put("nodeId", "sample-node")
                put("command", command)
                put("paramsJSON", if (command == "maps.search") """{"query":"Sample museum"}""" else "{}")
            })
        }
        private fun JsonObject.params() = get("params")!!.jsonObject
    }
}

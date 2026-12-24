// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import kotlin.io.encoding.Base64

class NodeSetupTest {
    private val session = "00".repeat(16)
    private val pin = "11".repeat(32)
    private val id = "630dcd2966c4336691125448bbb25b4ff412a49c732db2c8abc1b8581bd710dd"
    private val public = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val address = "192.168.10.2:8443"
    private val qr = SetupEndpoint.parse("openclaw://pair/$address/$session/$pin", true)
    private val target = OperatorTarget(UserId("@me:test"), RoomId("!dm:test"), UserId("@nova:test"), DeviceId("TEST"))

    private fun response(device: String = id, expires: Long = 5000L, scheme: String = "wss") = buildJsonObject {
        put("deviceId", device)
        put("expiresAtMs", expires)
        val data = """{"url":"$scheme://gateway.invalid:19443","bootstrapToken":"fixture-only"}"""
        put("setupCode", Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(data.encodeToByteArray()))
    }

    private inner class Operator : AssistantOperatorAccess {
        var current: OperatorTarget? = target
        var paired = true
        var allowed = true
        var identity = "operator"
        var issued = 0
        var reads = 0
        var status: JsonObject? = null
        var during: () -> Unit = {}
        var reply = response()
        override suspend fun currentTarget(account: io.element.android.libraries.matrix.api.core.SessionId) = current
        override suspend fun isPaired(target: OperatorTarget) = paired
        override suspend fun publicIdentity(target: OperatorTarget) = error("Unexpected identity request")
        override suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean) = error("Unexpected bootstrap")
        override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T =
            action(object : AssistantOperatorSession {
                override val operatorId = identity
                override val methods = if (allowed) setOf(NODE_SETUP, NODE_STATUS) else emptySet()
                override suspend fun request(method: String, parameters: JsonObject): JsonObject {
                    if (method == NODE_STATUS) {
                        reads++
                        assertThat(parameters).isEqualTo(buildJsonObject { put("deviceId", id) })
                        during()
                        return requireNotNull(status)
                    }
                    issued++
                    assertThat(method).isEqualTo("device.pair.setupNode")
                    assertThat(parameters).isEqualTo(buildJsonObject { put("deviceId", id); put("publicKey", public) })
                    during()
                    return reply
                }
            })
    }

    private inner class Device : SetupLink {
        override var pin = this@NodeSetupTest.pin
        var identity = id
        var sid = session
        var state = "confirmed"
        var remaining = 120000
        var now = 0L
        var breakFinish = false
        var finishSession = session
        var holdFinish = false
        var waitOnce = false
        val calls = mutableListOf<String>()
        val operator = Operator()
        var endpoint = qr
        val setup by lazy { NodeSetup(endpoint, this, { now }, { 100L }, ByteArray(32) { 0x22 }) }

        suspend fun pair(accept: suspend (SetupChallenge) -> String = { "17990057" }) =
            setup.run(accept) { operator.issueSetup(target, "operator", it) }

        override suspend fun post(path: String, body: JsonObject): JsonObject {
            calls.add(path)
            assertThat(body.toString()).doesNotContain("17990057")
            if (path == "start") {
                assertThat(body["commit"]).isEqualTo(JsonPrimitive("9f72ea0cf49536e3c66c787f705186df9a4378083753ae9536d65b3ad7fcddc4"))
                return buildJsonObject {
                    put("session", sid)
                    put("deviceId", identity)
                    put("publicKey", public)
                    put("nonce", "33".repeat(32))
                    put("remainingMs", remaining)
                }
            }
            assertThat(body["session"]).isEqualTo(JsonPrimitive(sid))
            val answer = when (path) {
                "reveal" -> {
                    assertThat(body["nonce"]).isEqualTo(JsonPrimitive("22".repeat(32)))
                    "pending"
                }
                "status" -> if (waitOnce) { waitOnce = false; "pending" } else state
                "finish" -> {
                    assertThat(body).isEqualTo(JsonObject(response() + ("session" to JsonPrimitive(session))))
                    if (breakFinish) error("Lost reply")
                    if (holdFinish) awaitCancellation()
                    return buildJsonObject { put("session", finishSession); put("state", "accepted") }
                }
                "cancel" -> "cancelled"
                else -> error("Unknown endpoint")
            }
            return buildJsonObject { put("session", sid); put("state", answer) }
        }
    }

    @Test
    fun bothPathsMatchCommaVectorAndIssueOnlyAfterConfirmation() = runTest {
        for (entry in listOf(qr, SetupEndpoint.parse(address, false))) {
            val device = Device().apply { endpoint = entry; waitOnce = true }
            device.pair {
                assertThat(it.digits).isEqualTo("17990057")
                assertThat(it.peer.id).isEqualTo(id)
                assertThat(device.operator.issued).isEqualTo(0)
                it.digits
            }
            assertThat(device.calls).containsExactly("start", "reveal", "status", "status", "finish").inOrder()
            assertThat(runCatching { device.pair() }.isFailure).isTrue()
            assertThat(device.operator.issued).isEqualTo(1)
        }
    }

    @Test
    fun bindingAndPermissionsFailClosed() = runTest {
        val failures = listOf<Device.() -> Unit>(
            { pin = "ee".repeat(32) }, { identity = "ff".repeat(32) }, { sid = "ff".repeat(16) },
            { remaining = 0 }, { remaining = 180001 }, { state = "cancelled" },
            { operator.current = null }, { operator.identity = "other" }, { operator.allowed = false }, { operator.paired = false },
        )
        for (change in failures) {
            val device = Device().apply(change)
            assertThat(runCatching { device.pair() }.isFailure).isTrue()
            assertThat(device.operator.issued).isEqualTo(0)
            assertThat(device.calls).doesNotContain("finish")
        }
    }

    @Test
    fun wrongCodeAbortAndTimeoutNeverIssue() = runTest {
        val wrong = Device()
        assertThat(runCatching { wrong.pair { "00000000" } }.isFailure).isTrue()
        assertThat(wrong.calls).containsExactly("start", "reveal", "cancel").inOrder()
        val expired = Device().apply { state = "pending"; remaining = 1001 }
        assertThat(runCatching { expired.pair() }.isFailure).isTrue()
        val cancel = Device()
        val job = launch { cancel.pair { awaitCancellation() } }
        testScheduler.runCurrent()
        job.cancel(CancellationException("Closed"))
        job.join()
        for (device in listOf(wrong, expired, cancel)) {
            assertThat(device.operator.issued).isEqualTo(0)
            assertThat(device.calls.last()).isEqualTo("cancel")
        }
    }

    @Test
    fun neverForwardExpiredUnboundOrInsecureSetup() = runTest {
        val changes = listOf<Operator.() -> Unit>(
            { reply = response(expires = 99L) }, { reply = response(device = "00".repeat(32)) },
            { reply = response(scheme = "ws") }, { during = { current = null } },
        )
        for (change in changes) {
            val device = Device()
            device.operator.change()
            assertThat(runCatching { device.pair() }.isFailure).isTrue()
            assertThat(device.calls.last()).isEqualTo("cancel")
            assertThat(device.operator.issued).isEqualTo(1)
        }
    }

    @Test
    fun uncertainTransferIsNeverRetried() = runTest {
        val device = Device().apply { breakFinish = true }
        assertThat(runCatching { device.pair() }.isFailure).isTrue()
        assertThat(device.setup.delivering).isTrue()
        assertThat(device.calls).containsExactly("start", "reveal", "status", "finish").inOrder()
        assertThat(device.operator.issued).isEqualTo(1)
    }

    @Test
    fun concurrentAttemptAndSecondTapNeverIssueTwice() = runTest {
        val device = Device()
        val decision = kotlinx.coroutines.CompletableDeferred<String>()
        val first = launch { device.pair { decision.await() } }
        testScheduler.runCurrent()
        assertThat(runCatching { device.pair() }.isFailure).isTrue()
        assertThat(device.operator.issued).isEqualTo(0)
        decision.complete("17990057")
        first.join()
        assertThat(runCatching { device.pair() }.isFailure).isTrue()
        assertThat(device.calls).containsExactly("start", "reveal", "status", "finish").inOrder()
        assertThat(device.operator.issued).isEqualTo(1)
    }

private val reference = NodeReference(target, "operator", id)

    private fun report(connected: Boolean, assigned: Boolean, voice: Boolean) = buildJsonObject {
        put("deviceId", id)
        put("paired", true)
        put("connected", connected)
        put("assigned", assigned)
        put("voice", voice)
    }

    @Test
    fun lostHandoffReadsOnlyTheBoundNodeAndSeparatesVoiceFromConnection() = runTest {
        val device = Device().apply { breakFinish = true }
        assertThat(runCatching { device.pair() }.isFailure).isTrue()
        val operator = device.operator
        for (case in listOf(
            NodeStatus.Verified(true, true, true, false),
            NodeStatus.Verified(true, true, true, true),
            NodeStatus.Verified(true, false, true, false),
            NodeStatus.Verified(true, true, false, false),
        )) {
            operator.status = report(case.connected, case.assigned, case.voice)
            assertThat(operator.readNodeStatus(reference)).isEqualTo(case)
        }
        assertThat(operator.reads).isEqualTo(4)
        assertThat(operator.issued).isEqualTo(1)
        assertThat(device.calls.count { it == "finish" }).isEqualTo(1)
    }

    @Test
    fun unknownForbiddenAndWrongTargetNeverBecomeVerified() = runTest {
        val valid = report(true, true, true)
        val cases = listOf<Operator.() -> Unit>(
            { paired = false }, { allowed = false }, { current = null }, { identity = "other" },
            { during = { current = null } }, { during = { paired = false } }, { status = null },
            { status = JsonObject(valid - "assigned") },
            { status = report(true, false, true) },
            { status = JsonObject(valid + ("paired" to JsonPrimitive(false))) },
            { status = JsonObject(valid + ("voice" to JsonPrimitive("true"))) },
            { status = JsonObject(valid + ("deviceId" to JsonPrimitive("ff".repeat(32)))) },
            { status = JsonObject(valid + ("profileId" to JsonPrimitive("other"))) },
        )
        for (change in cases) {
            val operator = Operator().apply { status = valid; change() }
            assertThat(operator.readNodeStatus(reference)).isEqualTo(NodeStatus.Unknown)
            assertThat(operator.issued).isEqualTo(0)
        }
    }

    @Test
    fun noIssuanceAfterLossOfPairingBeforeConfirmation() = runTest {
        val device = Device()
        val result = runCatching { device.pair { device.operator.paired = false; it.digits } }
        assertThat(result.isFailure).isTrue()
        assertThat(device.operator.issued).isEqualTo(0)
        assertThat(device.calls.last()).isEqualTo("cancel")
    }

    @Test
    fun localIpOnlyAndExactQr() {
        for (bad in listOf("127.0.0.1:8123", "100.64.0.1:8443", "10.0.01.4:8443", "172.32.0.2:9999", "8.8.8.8:8080",
            "host.invalid:8123", "192.168.1.1:80", "10.2.3.4:65536", "$address/path", "$address?x", "$address@host")) {
            assertThat(runCatching { SetupEndpoint.parse(bad, false) }.isFailure).isTrue()
            assertThat(runCatching { SetupEndpoint.parse("openclaw://pair/$bad/$session/$pin", true) }.isFailure).isTrue()
        }
        fun ip(last: Int) = InetAddress.getByAddress(byteArrayOf(10, 0, 0, last.toByte())) as Inet4Address
        assertThat(onLink(ip(1), 24, ip(2))).isTrue()
        for (last in listOf(0, 1, 255, 129)) assertThat(onLink(ip(1), 25, ip(last))).isFalse()
    }

    @Test
    fun directSetupKeepsOneWifiPathUntilTheTransferEnds() {
        fun ip(last: Int) = InetAddress.getByAddress(byteArrayOf(10, 0, 0, last.toByte())) as Inet4Address
        val hotspot = SetupWifiPath("swlan0", 1, ip(1), 24)
        val wifi = SetupWifiPath("wlan0", 2, ip(2), 24)
        for (next in listOf(
            emptySequence(), sequenceOf(wifi, hotspot), sequenceOf(wifi),
            sequenceOf(hotspot.copy(index = 3)), sequenceOf(hotspot.copy(name = "wlan1")),
            sequenceOf(hotspot.copy(local = ip(3))), sequenceOf(hotspot.copy(prefix = 25)),
        )) {
            val route = SetupRoute()
            assertThat(route.verify(sequenceOf(hotspot))).isEqualTo(hotspot)
            assertThat(route.verify(sequenceOf(hotspot.copy()))).isEqualTo(hotspot)
            assertThat(runCatching { route.verify(next) }.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        }
        assertThat(runCatching { SetupRoute().verify(sequenceOf(wifi, hotspot)) }.isFailure).isTrue()
        assertThat(SetupRoute().verify(sequenceOf(wifi))).isEqualTo(wifi)
    }

    @Test
    fun setupSocketMustUseTheSelectedPathEvenWithAnExplicitNetwork() {
        val wifi = SetupWifiPath("wlan0", 2, InetAddress.getByName("192.168.10.1") as Inet4Address, 24)
        val other = wifi.copy(local = InetAddress.getByName("192.168.10.5") as Inet4Address)
        val route = SetupRoute()
        route.verify(sequenceOf(wifi))
        route.verifySource(sequenceOf(wifi), wifi.local)
        assertThat(runCatching { route.verifySource(sequenceOf(wifi), null) }.isFailure).isTrue()
        assertThat(runCatching { route.verifySource(sequenceOf(wifi), other.local) }.isFailure).isTrue()
        assertThat(runCatching { route.verifySource(sequenceOf(other), other.local) }.isFailure).isTrue()
        assertThat(runCatching { route.verifySource(sequenceOf(wifi, other), wifi.local) }.isFailure).isTrue()
    }

    @Test
    fun otherProfileDuringIssueOrReadbackNeverReceivesAnAnswer() = runTest {
        val other = target.copy(account = UserId("@other:test"), room = RoomId("!other:test"))
        val device = Device()
        device.operator.during = { device.operator.current = other }
        assertThat(runCatching { device.pair() }.isFailure).isTrue()
        assertThat(device.calls).doesNotContain("finish")
        assertThat(device.operator.issued).isEqualTo(1)
        device.operator.status = report(true, true, true)
        assertThat(device.operator.readNodeStatus(reference)).isEqualTo(NodeStatus.Unknown)
        assertThat(device.operator.reads).isEqualTo(0)
        device.operator.current = target
        assertThat(device.operator.readNodeStatus(reference)).isEqualTo(NodeStatus.Unknown)
        assertThat(device.operator.reads).isEqualTo(1)
        assertThat(device.operator.issued).isEqualTo(1)
    }

    @Test
    fun wrongReceiptAndCancellationDuringFinishNeverRetryOrRevoke() = runTest {
        for (blocked in listOf(true, false)) {
            val device = Device().apply { finishSession = "ff".repeat(16); holdFinish = blocked }
            val run = launch { assertThat(runCatching { device.pair() }.isFailure).isTrue() }
            testScheduler.runCurrent()
            if (blocked) run.cancel()
            run.join()
            assertThat(device.setup.delivering).isTrue()
            assertThat(runCatching { device.pair() }.isFailure).isTrue()
            assertThat(device.calls).containsExactly("start", "reveal", "status", "finish").inOrder()
            assertThat(device.operator.issued).isEqualTo(1)
        }
    }
}

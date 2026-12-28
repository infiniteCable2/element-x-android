// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.io.encoding.Base64

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class InventoryNodeLinkTest {
    private val target = OperatorTarget(UserId("@me:test"), RoomId("!dm:test"), UserId("@bot:test"), DeviceId("G"))
    private val node = SetupPeer(
        "630dcd2966c4336691125448bbb25b4ff412a49c732db2c8abc1b8581bd710dd", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8",
    )
    private val ref = NodeReference(target, "operator", node.id)
    private val revision = "a".repeat(64)
    private val page = Json.parseToJsonElement(
        """{"revision":"$revision","canManage":true,"sites":[],"rooms":[],
            "devices":[{"id":"d","name":"Radio","kind":"speaker","provider":"test","editable":true}],
            "offers":[{"id":"o","name":"Radio","kind":"speaker","provider":"test"}]}""",
    ) as JsonObject

    private fun status(id: String? = "d") = buildJsonObject {
        put("deviceId", node.id)
        put("paired", true)
        put("connected", false)
        put("assigned", true)
        put("voice", false)
        if (id != null) put("inventoryDeviceId", id)
    }

    private inner class Access : AssistantOperatorAccess, AssistantOperatorSession {
        var current = target
        var offline = false
        var paired = true
        override var personalNodeSetup = false
        var reopen: () -> JsonObject = { error("Unexpected review request") }
        var beforeInventory: suspend () -> Unit = {}
        var inventory = page
        var nodes = Json.parseToJsonElement("""{"nodes":[{"nodeId":"${node.id}","displayName":"Test node"}]}""") as JsonObject
        var reply: suspend () -> JsonObject = { status() }
        override var methods = setOf(LIST_INVENTORY, UPDATE_INVENTORY, NODE_SETUP, NODE_STATUS)
        override var operatorId = "operator"
        val calls = mutableListOf<Pair<String, JsonObject>>()
        override suspend fun currentTarget(account: UserId) = current
        override suspend fun isPaired(target: OperatorTarget) = paired
        override suspend fun publicIdentity(target: OperatorTarget) = error("No identity change")
        override suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean) = error("No bootstrap")
        override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T {
            check(!offline) { "Session interrupted" }
            return action(this)
        }

        override suspend fun request(method: String, parameters: JsonObject): JsonObject {
            calls.add(method to parameters)
            return when (method) {
                "node.list" -> nodes
                "node.pair.list" -> Json.parseToJsonElement("""{"pending":[],"paired":[]}""") as JsonObject
                LIST_INVENTORY -> {
                    beforeInventory()
                    check("offset" !in parameters) { "Second page interrupted" }
                    inventory
                }
                NODE_STATUS -> reply()
                NODE_SETUP -> if ("resume" in parameters) reopen() else buildJsonObject {
                    val data = """{"url":"wss://gateway.invalid","bootstrapToken":"fixture-only"}"""
                    put("setupCode", Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(data.encodeToByteArray()))
                    put("deviceId", node.id)
                    put("expiresAtMs", 5000L)
                }
                else -> error("No device mutation expected")
            }
        }

        fun model(scope: CoroutineScope) = AssistantConsoleModel(this, AssistantInbox(this), target.account, target, ConsolePage.Inventory(false), scope)
    }

    private fun Access.detailModel(scope: CoroutineScope): AssistantConsoleModel {
        methods = setOf("node.list", NODE_STATUS)
        return AssistantConsoleModel(this, AssistantInbox(this), target.account, target, ConsolePage.Devices, scope)
    }

    @Test
    fun onlyAConfirmedDenialRemovesTheOpenNodeAndReloadsTheCatalog() = runTest {
        val access = Access()
        val model = access.detailModel(this)
        model.show()
        runCurrent()
        val listed = (model.content.value as ConsoleContent.Devices).devices.nodes.single()
        model.show(ConsolePage.Device(listed))
        runCurrent()
        val detail = model.content.value as ConsoleContent.Device
        assertThat(detail.reference).isEqualTo(ref)
        access.reply = { error("Offline") }
        assertThat(model.status(ref)).isEqualTo(NodeStatus.Unknown)
        runCurrent()
        assertThat(model.content.value).isSameInstanceAs(detail)
        access.nodes = Json.parseToJsonElement("""{"nodes":[]}""") as JsonObject
        access.reply = { throw NodeStatusDenied() }
        assertThat(model.status(ref)).isEqualTo(NodeStatus.Unknown)
        runCurrent()
        assertThat(model.page.value).isEqualTo(ConsolePage.Devices)
        assertThat((model.content.value as ConsoleContent.Devices).devices.nodes).isEmpty()
        assertThat(model.back()).isFalse()
        assertThat(access.calls.map { it.first }).containsExactly("node.list", "node.list", NODE_STATUS, NODE_STATUS, "node.list").inOrder()
    }

    @Test
    fun delayedDenialCannotCloseAReopenedDetailForTheSameDevice() = runTest {
        val access = Access()
        val model = access.detailModel(this)
        model.show()
        runCurrent()
        val listed = (model.content.value as ConsoleContent.Devices).devices.nodes.single()
        model.show(ConsolePage.Device(listed))
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        access.reply = {
            gate.await()
            throw NodeStatusDenied()
        }
        val old = async { model.status(ref) }
        runCurrent()
        model.show()
        runCurrent()
        val reopened = model.content.value as ConsoleContent.Device
        gate.complete(Unit)
        runCurrent()
        assertThat(old.await()).isEqualTo(NodeStatus.Unknown)
        assertThat(model.content.value).isSameInstanceAs(reopened)
    }

    private fun AssistantConsoleModel.stock() = content.value as ConsoleContent.Stock

    @Test
    fun automaticCheckCannotResumePairingOrReplayItsStatus() = runTest {
        val access = Access()
        access.personalNodeSetup = true
        val model = access.model(this)
        model.show()
        runCurrent()
        val before = model.stock()
        model.issueSetup(before.owner, node)
        access.reply = { status(null) }
        model.afterSetup(before, ref)
        runCurrent()
        val pending = model.stock()
        assertThat((pending.link as InventoryLink.Pending).state).isEqualTo(InventoryLink.Pending.State.Assigned)
        val count = access.calls.size
        model.refreshVisibleInventory(pending) { true }
        val fresh = model.stock()
        assertThat(fresh.canResumeReview).isFalse()
        val held = fresh.link as InventoryLink.Pending
        assertThat(held.reference).isEqualTo(ref)
        assertThat(held.pairingConfirmed).isFalse()
        model.recheckInventoryLink(fresh, resumeReview = true)
        runCurrent()
        assertThat(access.calls.drop(count).map { it.first }).containsExactly(LIST_INVENTORY)
        access.reply = { status("d") }
        model.recheckInventoryLink(fresh)
        runCurrent()
        val matched = model.stock()
        assertThat(matched.match?.forStock(matched.inventory)?.id).isEqualTo("d")
        model.refreshVisibleInventory(matched) { true }
        assertThat(model.stock().link).isNull()
        assertThat(access.calls.drop(count).map { it.first }).containsExactly(LIST_INVENTORY, LIST_INVENTORY, NODE_STATUS, LIST_INVENTORY).inOrder()
    }

    @Test
    fun lateReadCannotDisplaceANewerListOrDeviceSetup() = runTest {
        for (setup in listOf(false, true)) {
            val access = Access()
            val model = access.model(this)
            model.show()
            runCurrent()
            val before = model.stock()
            var browsing = true
            val response = CompletableDeferred<Unit>()
            access.beforeInventory = { response.await() }
            val late = async { model.refreshVisibleInventory(before) { browsing } }
            runCurrent()
            assertThat(late.isCompleted).isFalse()
            access.beforeInventory = {}
            if (setup) {
                browsing = false
            } else {
                model.show()
                runCurrent()
                assertThat(model.stock()).isNotSameInstanceAs(before)
            }
            val expected = model.stock()
            response.complete(Unit)
            late.await()
            assertThat(model.stock()).isSameInstanceAs(expected)
            model.refreshVisibleInventory(before) { browsing }
            assertThat(access.calls).hasSize(if (setup) 2 else 3)
        }
    }

    @Test
    fun stalledInventoryReadDropsDetailsAndDoesNotRetry() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        access.beforeInventory = { awaitCancellation() }
        val before = model.stock()
        val waiting = async { model.refreshVisibleInventory(before) { true } }
        advanceTimeBy(25_001)
        assertThat(waiting.isCompleted).isTrue()
        waiting.await()
        assertThat(model.content.value).isEqualTo(ConsoleContent.InventoryUnavailable)
        advanceTimeBy(GATEWAY_SNAPSHOT_MS * 2)
        assertThat(access.calls.map { it.first }).containsExactly(LIST_INVENTORY, LIST_INVENTORY)
    }

    @Test
    fun setupChecksTheCurrentLoginBeforeLocalDiscoveryWithoutIssuingAGrant() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        val offer = model.stock().owner
        assertThat(model.canStartSetup(offer)).isTrue()
        access.methods -= NODE_SETUP
        assertThat(model.canStartSetup(offer)).isFalse()
        access.methods += NODE_SETUP
        access.operatorId = "another"
        assertThat(model.canStartSetup(offer)).isFalse()
        access.operatorId = "operator"
        access.offline = true
        assertThat(model.canStartSetup(offer)).isFalse()
        access.offline = false
        access.paired = false
        assertThat(model.canStartSetup(offer)).isFalse()
        access.paired = true
        model.show()
        runCurrent()
        assertThat(model.canStartSetup(offer)).isFalse()
        assertThat(model.canStartSetup(model.stock().owner)).isTrue()
        assertThat(access.calls.map { it.first }).containsExactly(LIST_INVENTORY, LIST_INVENTORY)
    }

    @Test
    fun onlyExplicitReviewCanRecoverTheCurrentAttemptAndAReadConfirmsIt() = runTest {
        val access = Access().apply {
            personalNodeSetup = true
            reply = { error("No receipt") }
        }
        val model = access.model(this)
        model.show()
        runCurrent()
        val initial = model.stock()
        model.issueSetup(initial.owner, node)
        model.afterSetup(initial, ref)
        runCurrent()
        val missing = model.stock()
        assertThat(missing.canResumeReview).isTrue()
        model.recheckInventoryLink(missing)
        runCurrent()
        model.recheckInventoryLink(missing, resumeReview = true)
        runCurrent()
        assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(1)
        val current = model.stock()
        access.reopen = {
            access.reply = { JsonObject(status(null) + ("assigned" to JsonPrimitive(false))) }
            error("Acknowledgement lost")
        }
        repeat(2) { model.recheckInventoryLink(current, resumeReview = true) }
        runCurrent()
        val requests = access.calls.filter { it.first == NODE_SETUP }
        assertThat(requests).hasSize(2)
        assertThat(requests.last().second).isEqualTo(buildJsonObject { put("deviceId", node.id); put("resume", true) })
        assertThat(access.calls.last().first).isEqualTo(NODE_STATUS)
        val result = model.stock()
        assertThat(result.canResumeReview).isFalse()
        assertThat(result.match).isNull()
        assertThat((result.link as InventoryLink.Pending).state).isEqualTo(InventoryLink.Pending.State.Paired)
        model.recheckInventoryLink(result, resumeReview = true)
        runCurrent()
        assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(2)
    }

    @Test
    fun lostPersonalScopeBeforeTapCannotReopenAReview() = runTest {
        val access = Access().apply {
            personalNodeSetup = true
            reply = { error("No receipt") }
        }
        val model = access.model(this)
        model.show()
        runCurrent()
        val initial = model.stock()
        model.issueSetup(initial.owner, node)
        model.afterSetup(initial, ref)
        runCurrent()
        assertThat(model.stock().canResumeReview).isTrue()
        access.personalNodeSetup = false
        model.recheckInventoryLink(model.stock(), resumeReview = true)
        runCurrent()
        assertThat(model.stock().canResumeReview).isFalse()
        assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(1)
    }

    @Test
    fun reviewRequiresExactCredentialsAndStrictAcknowledgement() = runTest {
        val access = Access().apply { personalNodeSetup = true }
        for (invalid in listOf(ref.copy(operator = "other"), ref.copy(id = "bad"))) {
            assertThat(runCatching { access.resumeNodeReview(invalid) }.isFailure).isTrue()
        }
        assertThat(access.calls).isEmpty()
        val ok = buildJsonObject { put("deviceId", node.id); put("resumed", true) }
        for (bad in listOf(
            JsonObject(ok + ("deviceId" to JsonPrimitive("other"))),
            JsonObject(ok + ("resumed" to JsonPrimitive("true"))),
            JsonObject(ok + ("setupCode" to JsonPrimitive("unexpected"))),
        )) {
            access.reopen = { bad }
            assertThat(runCatching { access.resumeNodeReview(ref) }.isFailure).isTrue()
        }
        access.reopen = { ok }
        access.resumeNodeReview(ref)
    }

    @Test
    fun returnReadsOnceOnFreshInventoryAndManualRefreshDropsTheShortcut() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        val original = model.stock()
        model.issueSetup(original.owner, node)
        access.inventory = JsonObject(page + ("revision" to JsonPrimitive("b".repeat(64))))
        repeat(2) { model.afterSetup(original, ref) }
        runCurrent()
        val fresh = model.stock()
        assertThat(fresh.match?.forStock(fresh.inventory)).isSameInstanceAs(fresh.inventory.devices.single())
        assertThat(fresh.match?.forStock(fresh.inventory.copy())).isNull()
        assertThat(fresh.match?.forStock(original.inventory)).isNull()
        assertThat(access.calls.map { it.first }).containsExactly(LIST_INVENTORY, NODE_SETUP, LIST_INVENTORY, NODE_STATUS).inOrder()
        assertThat(access.calls.last().second).isEqualTo(buildJsonObject {
            put("deviceId", ref.id)
            put("inventoryRevision", "b".repeat(64))
        })
        model.show()
        runCurrent()
        assertThat(model.stock().match).isNull()
        assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(1)
    }

    @Test
    fun interruptedSetupRefreshUsesOnlyTheOriginalNodeAndFreshInventory() = runTest {
        for (duringSession in listOf(false, true)) {
            val access = Access()
            val model = access.model(this)
            model.show()
            runCurrent()
            val initial = model.stock()
            model.issueSetup(initial.owner, node)
            access.offline = duringSession
            access.inventory = JsonObject(page + ("nextOffset" to JsonPrimitive(2)))
            model.afterSetup(initial, ref)
            runCurrent()
            assertThat(model.content.value).isInstanceOf(ConsoleContent.InventoryInterrupted::class.java)
            if (!duringSession) assertThat(access.calls.last().second["offset"]).isEqualTo(JsonPrimitive(2))
            assertThat(access.calls.none { it.first == NODE_STATUS }).isTrue()

            access.offline = false
            val version = "b".repeat(64)
            access.inventory = JsonObject(page + ("revision" to JsonPrimitive(version)))
            access.reply = { status("o") }
            model.show()
            runCurrent()
            val fresh = model.stock()
            assertThat(fresh.match?.forStock(fresh.inventory)).isSameInstanceAs(fresh.inventory.offers.single())
            assertThat(access.calls.last().second).isEqualTo(buildJsonObject {
                put("deviceId", ref.id)
                put("inventoryRevision", version)
            })
            model.show()
            runCurrent()
            assertThat(model.stock().link).isNull()
            assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(1)
            assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(1)
            assertThat(access.calls.none { it.first == UPDATE_INVENTORY }).isTrue()
        }
    }

    @Test
    fun interruptedRecheckNeverRevivesRevokedPairingOrAnOldMatch() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        val initial = model.stock()
        model.issueSetup(initial.owner, node)
        access.reply = { status(null) }
        model.afterSetup(initial, ref)
        runCurrent()
        val pending = model.stock()
        access.offline = true
        model.recheckInventoryLink(pending)
        runCurrent()
        model.show()
        runCurrent()
        assertThat(model.content.value is ConsoleContent.Stock).isFalse()
        access.offline = false
        access.reply = { JsonObject(status(null) + ("paired" to JsonPrimitive(false))) }
        model.show()
        runCurrent()
        assertThat(model.stock().link).isNull()
        assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(2)
        assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(1)
    }

    @Test
    fun interruptedReadIsDiscardedOnOwnerChangeRevocationOrLeavingTheScreen() = runTest {
        for (change in 0..5) {
            val access = Access()
            val model = access.model(this)
            model.show()
            runCurrent()
            val initial = model.stock()
            model.issueSetup(initial.owner, node)
            access.offline = true
            model.afterSetup(initial, ref)
            runCurrent()
            assertThat(model.content.value).isInstanceOf(ConsoleContent.InventoryInterrupted::class.java)
            access.offline = false
            when (change) {
                0 -> access.current = target.copy(room = RoomId("!other:test"))
                1 -> access.operatorId = "other"
                2 -> access.paired = false
                3 -> access.methods -= NODE_SETUP
                4 -> access.methods -= LIST_INVENTORY
                5 -> {
                    model.show(ConsolePage.Inventory(true))
                    runCurrent()
                    assertThat(model.back()).isTrue()
                }
            }
            if (change != 5) model.show()
            runCurrent()
            if (change == 3 || change == 5) {
                assertThat(model.stock().link).isNull()
            } else {
                assertThat(model.content.value).isEqualTo(ConsoleContent.InventoryUnavailable)
                assertThat(access.calls.map { it.first }).containsExactly(LIST_INVENTORY, NODE_SETUP).inOrder()
            }
            access.current = target
            access.operatorId = ref.operator
            access.paired = true
            access.methods += setOf(NODE_SETUP, LIST_INVENTORY)
            model.show()
            runCurrent()
            assertThat(model.stock().link).isNull()
            assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(1)
            assertThat(access.calls.none { it.first == NODE_STATUS || it.first == UPDATE_INVENTORY }).isTrue()
        }
    }

    @Test
    fun unissuedOrMismatchedReferenceAndUnsupportedMethodNeverProbe() = runTest {
        for (case in 0..4) {
            val access = Access()
            val model = access.model(this)
            model.show()
            runCurrent()
            val original = model.stock()
            if (case != 0) model.issueSetup(original.owner, node)
            val issued = when (case) {
                1 -> ref.copy(operator = "other")
                2 -> ref.copy(target = target.copy(room = RoomId("!other:test")))
                3 -> ref.copy(id = "f".repeat(64))
                else -> ref
            }
            if (case == 4) access.methods -= NODE_STATUS
            model.afterSetup(original, issued)
            runCurrent()
            assertThat(model.stock().match).isNull()
            assertThat(access.calls.none { it.first == NODE_STATUS }).isTrue()
        }
    }

    @Test
    fun setupReturnStopsBeforeReadingAnotherOperatorsInventory() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        val shown = model.stock()
        model.issueSetup(shown.owner, node)
        access.operatorId = "replacement"
        model.afterSetup(shown, ref)
        runCurrent()
        assertThat(access.calls.map { it.first }).containsExactly(LIST_INVENTORY, NODE_SETUP).inOrder()
        assertThat(model.content.value).isEqualTo(ConsoleContent.InventoryUnavailable)

        model.show()
        runCurrent()
        assertThat(model.stock().owner.operator).isEqualTo("replacement")
        assertThat(model.stock().link).isNull()
        assertThat(access.calls.map { it.first }).containsExactly(LIST_INVENTORY, NODE_SETUP, LIST_INVENTORY).inOrder()
    }

    @Test
    fun gatewaySetupReturnStopsBeforeReadingAnotherOperatorsDevices() = runTest {
        val access = Access()
        access.methods += "node.pair.list"
        val model = access.model(this)
        model.show(ConsolePage.Devices)
        runCurrent()
        val shown = model.content.value as ConsoleContent.Devices
        model.issueSetup(requireNotNull(shown.offer), node)
        access.operatorId = "replacement"
        model.afterSetup(shown, ref)
        runCurrent()
        assertThat(access.calls.map { it.first }).containsExactly("node.pair.list", NODE_SETUP).inOrder()
        assertThat(model.content.value).isEqualTo(ConsoleContent.Unavailable)

        model.show()
        runCurrent()
        val fresh = model.content.value as ConsoleContent.Devices
        assertThat(fresh.owner?.operator).isEqualTo("replacement")
        assertThat(fresh.recent).isNull()
    }

    @Test
    fun gatewaySetupReturnRefreshesForTheOriginalOwner() = runTest {
        val access = Access()
        access.methods += "node.pair.list"
        val model = access.model(this)
        model.show(ConsolePage.Devices)
        runCurrent()
        val shown = model.content.value as ConsoleContent.Devices
        model.issueSetup(requireNotNull(shown.offer), node)
        repeat(2) { model.afterSetup(shown, ref) }
        runCurrent()
        val refreshed = model.content.value as ConsoleContent.Devices
        assertThat(refreshed.recent).isEqualTo(ref)
        model.afterSetup(shown, ref)
        runCurrent()
        assertThat(model.content.value).isSameInstanceAs(refreshed)
        assertThat(access.calls.map { it.first }).containsExactly("node.pair.list", NODE_SETUP, "node.pair.list").inOrder()
    }

    @Test
    fun gatewaySetupReturnDoesNotLoadAfterUnpairing() = runTest {
        val access = Access()
        access.methods += "node.pair.list"
        val model = access.model(this)
        model.show(ConsolePage.Devices)
        runCurrent()
        val shown = model.content.value as ConsoleContent.Devices
        model.issueSetup(requireNotNull(shown.offer), node)
        access.paired = false
        model.afterSetup(shown, ref)
        runCurrent()
        assertThat(model.content.value).isEqualTo(ConsoleContent.Unavailable)
        assertThat(access.calls.map { it.first }).containsExactly("node.pair.list", NODE_SETUP).inOrder()
    }

    @Test
    fun pendingLinkNeedsExplicitRefreshAndRechecksOnlyTheFreshRevision() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        val initial = model.stock()
        model.issueSetup(initial.owner, node)
        access.reply = { JsonObject(status(null) + ("assigned" to JsonPrimitive(false))) }
        model.afterSetup(initial, ref)
        runCurrent()
        val pending = model.stock()
        val link = pending.link as InventoryLink.Pending
        assertThat(link.reference).isEqualTo(ref)
        assertThat(link.state).isEqualTo(InventoryLink.Pending.State.Paired)
        assertThat(pending.match).isNull()
        advanceTimeBy(60_000)
        assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(1)

        // The personal assignment and the provider offer may become available separately.
        access.reply = { status(null) }
        repeat(2) { model.recheckInventoryLink(pending) }
        runCurrent()
        val assigned = model.stock()
        assertThat((assigned.link as InventoryLink.Pending).state).isEqualTo(InventoryLink.Pending.State.Assigned)
        assertThat(assigned.match).isNull()
        access.inventory = JsonObject(page + ("revision" to JsonPrimitive("c".repeat(64))))
        access.reply = { status("o") }
        model.recheckInventoryLink(pending)
        runCurrent()
        assertThat(model.stock()).isSameInstanceAs(assigned)
        model.recheckInventoryLink(assigned)
        runCurrent()
        val resolved = model.stock()
        assertThat(resolved.match?.forStock(resolved.inventory)).isSameInstanceAs(resolved.inventory.offers.single())
        assertThat(resolved.match?.forStock(assigned.inventory)).isNull()
        model.recheckInventoryLink(resolved)
        runCurrent()
        assertThat(access.calls.last().second).isEqualTo(buildJsonObject {
            put("deviceId", ref.id)
            put("inventoryRevision", "c".repeat(64))
        })
        assertThat(access.calls.map { it.first }).containsExactly(
            LIST_INVENTORY, NODE_SETUP, LIST_INVENTORY, NODE_STATUS, LIST_INVENTORY, NODE_STATUS, LIST_INVENTORY, NODE_STATUS,
        ).inOrder()
    }

    @Test
    fun recheckStopsAtRevocationOrOwnerChangeAndIgnoresOldScreens() = runTest {
        for (case in 0..7) {
            val access = Access()
            val model = access.model(this)
            model.show()
            runCurrent()
            val initial = model.stock()
            model.issueSetup(initial.owner, node)
            access.reply = { status(null) }
            model.afterSetup(initial, ref)
            runCurrent()
            val pending = model.stock()
            when (case) {
                0 -> access.current = target.copy(room = RoomId("!other:test"))
                1 -> access.operatorId = "other"
                2 -> access.paired = false
                3 -> access.methods -= NODE_SETUP
                4 -> access.methods -= NODE_STATUS
                5 -> model.show()
                6 -> access.reply = { JsonObject(status(null) + ("paired" to JsonPrimitive(false))) }
                7 -> access.reply = { awaitCancellation() }
            }
            runCurrent()
            model.recheckInventoryLink(pending)
            runCurrent()
            if (case == 7) {
                model.show()
                runCurrent()
            }
            val result = model.content.value
            if (case <= 2) {
                assertThat(result).isEqualTo(ConsoleContent.InventoryUnavailable)
            } else {
                assertThat((result as ConsoleContent.Stock).link).isNull()
            }
            assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(if (case >= 6) 2 else 1)
            assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(1)
            assertThat(access.calls.none { it.first == UPDATE_INVENTORY }).isTrue()
        }
    }

    @Test
    fun onlyRevisionRequestAllowsAnExtraIdAndNeverMatchesByName() = runTest {
        val access = Access()
        val stock = access.readInventory()
        assertThat(access.readNodeStatus(ref)).isEqualTo(NodeStatus.Unknown)
        assertThat(access.calls.last().second).isEqualTo(buildJsonObject { put("deviceId", ref.id) })
        access.reply = { status(null) }
        assertThat(access.readNodeStatus(ref)).isEqualTo(NodeStatus.Verified(true, false, true, false))
        val bad = listOf(
            JsonObject(status(null) + ("paired" to JsonPrimitive(false))), status("Radio"), status("unknown"), status(""),
            JsonObject(status() + ("paired" to JsonPrimitive(false))),
            JsonObject(status() + ("assigned" to JsonPrimitive(false))),
            JsonObject(status() + ("assigned" to JsonPrimitive("true"))),
            JsonObject(status() + ("inventoryDeviceId" to JsonPrimitive(1))),
            JsonObject(status() + ("deviceId" to JsonPrimitive("b".repeat(64)))),
            JsonObject(status() + ("extra" to JsonPrimitive(true))),
            JsonObject(status() - "voice"),
        )
        for (reply in bad) {
            access.reply = { reply }
            assertThat(access.readInventoryLink(ref, stock)).isNull()
        }
        access.reply = { status("o") }
        val collision = stock.copy(devices = listOf(stock.devices.single().copy(id = "o")))
        assertThat(access.readInventoryLink(ref, collision)).isNull()
        assertThat((access.readInventoryLink(ref, stock) as InventoryMatch).forStock(stock)).isSameInstanceAs(stock.offers.single())
        assertThat(access.readInventoryLink(ref, stock.copy(canManage = false))).isNull()
        access.methods -= UPDATE_INVENTORY
        assertThat(access.readInventoryLink(ref, stock)).isNull()
    }

    @Test
    fun timeoutOrUnsupportedParametersPreserveManualInventoryWithoutRetry() = runTest {
        for (timeout in listOf(false, true)) {
            val access = Access()
            val model = access.model(this)
            model.show()
            runCurrent()
            val shown = model.stock()
            model.issueSetup(shown.owner, node)
            access.reply = { if (timeout) awaitCancellation() else error("Unsupported") }
            model.afterSetup(shown, ref)
            advanceTimeBy(4_001)
            runCurrent()
            assertThat((model.stock().link as InventoryLink.Pending).pairingConfirmed).isFalse()
            assertThat(model.stock().match).isNull()
            assertThat(model.stock().inventory.devices).hasSize(1)
            assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(1)
            assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(1)
        }
    }

    @Test
    fun profileLossAndRefreshWhileWaitingCannotPublishAnOldMatch() = runTest {
        for (case in 0..3) {
            val access = Access()
            val model = access.model(this)
            model.show()
            runCurrent()
            val shown = model.stock()
            model.issueSetup(shown.owner, node)
            access.reply = {
                when (case) {
                    0 -> access.current = target.copy(room = RoomId("!other:test"))
                    1 -> access.operatorId = "other"
                    2 -> access.paired = false
                    else -> awaitCancellation()
                }
                status()
            }
            model.afterSetup(shown, ref)
            runCurrent()
            if (case == 3) {
                model.show()
                runCurrent()
                assertThat(model.stock().match).isNull()
            } else {
                assertThat(model.content.value).isEqualTo(ConsoleContent.InventoryUnavailable)
            }
            assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(1)
        }
    }

    @Test
    fun earlyReadKeepsOnlyTheOriginalSetupReferenceUntilFirstPairing() = runTest {
        for (assigned in listOf(false, true)) {
            val access = Access()
            val model = access.model(this)
            model.show()
            runCurrent()
            val initial = model.stock()
            model.issueSetup(initial.owner, node)
            val early = JsonObject(status(null) + mapOf("paired" to JsonPrimitive(false), "assigned" to JsonPrimitive(assigned)))
            access.reply = { early }
            model.afterSetup(initial, ref)
            runCurrent()
            val first = model.stock()
            assertThat(first.match).isNull()
            val pending = first.link as InventoryLink.Pending
            assertThat(pending.reference).isEqualTo(ref)
            assertThat(pending.pairingConfirmed).isFalse()
            advanceTimeBy(30_000)
            assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(1)

            access.reply = { error("Offline") }
            model.recheckInventoryLink(first)
            runCurrent()
            val offline = model.stock()
            access.reply = { early }
            repeat(2) { model.recheckInventoryLink(offline) }
            runCurrent()
            val waiting = model.stock()
            assertThat((waiting.link as InventoryLink.Pending).pairingConfirmed).isFalse()
            assertThat(waiting.match).isNull()
            access.reply = { status("o") }
            model.recheckInventoryLink(first)
            runCurrent()
            assertThat(model.stock()).isSameInstanceAs(waiting)
            model.recheckInventoryLink(waiting)
            runCurrent()
            val resolved = model.stock()
            assertThat(resolved.match?.forStock(resolved.inventory)).isSameInstanceAs(resolved.inventory.offers.single())
            assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(4)
            assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(1)
            assertThat(access.calls.none { it.first == UPDATE_INVENTORY }).isTrue()
        }
    }

    @Test
    fun aConsumedReviewStaysClosedAcrossFailedStatusReads() = runTest {
        val access = Access().apply {
            personalNodeSetup = true
            reply = { status(null) }
        }
        val model = access.model(this)
        model.show()
        runCurrent()
        val initial = model.stock()
        model.issueSetup(initial.owner, node)
        model.afterSetup(initial, ref)
        runCurrent()
        assertThat((model.stock().link as InventoryLink.Pending).state).isEqualTo(InventoryLink.Pending.State.Assigned)
        access.reply = { error("Unavailable") }
        repeat(2) {
            model.recheckInventoryLink(model.stock())
            runCurrent()
            val stock = model.stock()
            assertThat((stock.link as InventoryLink.Pending).state).isEqualTo(InventoryLink.Pending.State.Unavailable)
            assertThat(stock.canResumeReview).isFalse()
            model.recheckInventoryLink(stock, resumeReview = true)
            runCurrent()
            assertThat(model.stock()).isSameInstanceAs(stock)
        }
        access.reply = { status(null) }
        model.recheckInventoryLink(model.stock())
        runCurrent()
        assertThat((model.stock().link as InventoryLink.Pending).state).isEqualTo(InventoryLink.Pending.State.Assigned)
        assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(1)
    }

    @Test
    fun unpairedAfterConfirmationEndsRecheckEvenAcrossAnOutage() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        val initial = model.stock()
        model.issueSetup(initial.owner, node)
        access.reply = { status(null) }
        model.afterSetup(initial, ref)
        runCurrent()
        assertThat((model.stock().link as InventoryLink.Pending).pairingConfirmed).isTrue()
        access.reply = { error("Offline") }
        model.recheckInventoryLink(model.stock())
        runCurrent()
        assertThat((model.stock().link as InventoryLink.Pending).pairingConfirmed).isFalse()
        access.reply = { JsonObject(status(null) + ("paired" to JsonPrimitive(false))) }
        model.recheckInventoryLink(model.stock())
        runCurrent()
        assertThat(model.stock().link).isNull()
        model.recheckInventoryLink(model.stock())
        runCurrent()
        assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(3)
    }

    @Test
    fun earlyReadRejectsAnUnpairedMatchOrAContradictoryReply() = runTest {
        val access = Access()
        val stock = access.readInventory()
        for (reply in listOf(
            JsonObject(status("o") + ("paired" to JsonPrimitive(false))),
            JsonObject(status(null) + mapOf("paired" to JsonPrimitive(false), "connected" to JsonPrimitive(true))),
            JsonObject(status(null) + mapOf("paired" to JsonPrimitive(false), "deviceId" to JsonPrimitive("b".repeat(64)))),
        )) {
            access.reply = { reply }
            val pending = InventoryLink.Pending(ref, InventoryLink.Pending.State.AwaitingPairing)
            assertThat(access.readInventoryLink(ref, stock, pending)).isNull()
        }
    }

    @Test
    fun lostReceiptAllowsOnlyAnExplicitReadAfterAssignment() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        val initial = model.stock()
        model.issueSetup(initial.owner, node)
        access.reply = { JsonObject(status(null) + ("assigned" to JsonPrimitive(false))) }
        model.afterSetup(initial, ref)
        runCurrent()

        // A restart drops the receipt before the durable profile link exists.
        val before = model.stock()
        access.reply = { error("Gateway declined operator request") }
        model.recheckInventoryLink(before)
        runCurrent()
        val unavailable = model.stock()
        assertThat((before.link as InventoryLink.Pending).pairingConfirmed).isTrue()
        assertThat((unavailable.link as InventoryLink.Pending).pairingConfirmed).isFalse()
        assertThat(unavailable.match).isNull()
        assertThat(unavailable.inventory.devices).hasSize(1)
        advanceTimeBy(60_000)
        assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(2)

        access.inventory = JsonObject(page + ("revision" to JsonPrimitive("c".repeat(64))))
        access.reply = { status("o") }
        model.recheckInventoryLink(before)
        runCurrent()
        assertThat(model.stock()).isSameInstanceAs(unavailable)
        repeat(2) { model.recheckInventoryLink(unavailable) }
        runCurrent()
        val resolved = model.stock()
        assertThat(resolved.match?.forStock(resolved.inventory)).isSameInstanceAs(resolved.inventory.offers.single())
        assertThat(resolved.match?.forStock(unavailable.inventory)).isNull()
        assertThat(access.calls.last().second).isEqualTo(buildJsonObject {
            put("deviceId", ref.id)
            put("inventoryRevision", "c".repeat(64))
        })
        assertThat(access.calls.map { it.first }).containsExactly(
            LIST_INVENTORY, NODE_SETUP, LIST_INVENTORY, NODE_STATUS, LIST_INVENTORY, NODE_STATUS, LIST_INVENTORY, NODE_STATUS,
        ).inOrder()
    }

    private fun unpaired() = JsonObject(status(null) + ("paired" to JsonPrimitive(false)))

    @Test
    fun setupPanelConfirmationSurvivesOnlyAsARecheckBoundary() = runTest {
        for (outage in listOf(false, true)) {
            val access = Access()
            val model = access.model(this)
            model.show()
            runCurrent()
            val initial = model.stock()
            model.issueSetup(initial.owner, node)
            access.reply = { status(null) }
            assertThat((model.status(ref) as NodeStatus.Verified).paired).isTrue()
            access.reply = { if (outage) error("Offline") else unpaired() }
            model.afterSetup(initial, ref)
            runCurrent()
            if (outage) {
                val pending = model.stock().link as InventoryLink.Pending
                assertThat(pending.pairingConfirmed).isFalse()
                access.reply = { unpaired() }
                model.recheckInventoryLink(model.stock())
                runCurrent()
            }
            assertThat(model.stock().link).isNull()
            assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(1)
            assertThat(access.calls.none { it.first == UPDATE_INVENTORY }).isTrue()
        }
    }

    @Test
    fun setupPanelWithdrawalEndsTheHintEvenWhenTheListReadIsInterrupted() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        val initial = model.stock()
        model.issueSetup(initial.owner, node)
        access.reply = { status(null) }
        assertThat((model.status(ref) as NodeStatus.Verified).paired).isTrue()
        access.reply = { unpaired() }
        assertThat((model.status(ref) as NodeStatus.Verified).paired).isFalse()
        access.offline = true
        model.afterSetup(initial, ref)
        runCurrent()
        access.offline = false
        access.reply = { status("o") }
        model.show()
        runCurrent()
        assertThat(model.stock().link).isNull()
        assertThat(access.calls.count { it.first == NODE_STATUS }).isEqualTo(2)
    }

    @Test
    fun oldStatusCannotConfirmANewAttemptWithTheSameFingerprint() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        model.issueSetup(model.stock().owner, node)
        val delayed = CompletableDeferred<JsonObject>()
        access.reply = { delayed.await() }
        val old = async { model.status(ref) }
        runCurrent()
        model.show()
        runCurrent()
        val fresh = model.stock()
        model.issueSetup(fresh.owner, node)
        delayed.complete(status(null))
        assertThat(old.await()).isEqualTo(NodeStatus.Unknown)
        access.reply = { unpaired() }
        assertThat((model.status(ref) as NodeStatus.Verified).paired).isFalse()
        model.afterSetup(fresh, ref)
        runCurrent()
        assertThat((model.stock().link as InventoryLink.Pending).state).isEqualTo(InventoryLink.Pending.State.AwaitingPairing)
        access.reply = { status("o") }
        model.recheckInventoryLink(model.stock())
        runCurrent()
        assertThat(model.stock().match?.forStock(model.stock().inventory)?.id).isEqualTo("o")
        assertThat(access.calls.count { it.first == NODE_SETUP }).isEqualTo(2)
    }
}

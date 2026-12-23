// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import kotlinx.coroutines.CoroutineScope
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
        var paired = true
        var inventory = page
        var reply: suspend () -> JsonObject = { status() }
        override var methods = setOf(LIST_INVENTORY, UPDATE_INVENTORY, NODE_SETUP, NODE_STATUS)
        override var operatorId = "operator"
        val calls = mutableListOf<Pair<String, JsonObject>>()
        override suspend fun currentTarget(account: UserId) = current
        override suspend fun isPaired(target: OperatorTarget) = paired
        override suspend fun publicIdentity(target: OperatorTarget) = error("No identity change")
        override suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean) = error("No bootstrap")
        override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T = action(this)
        override suspend fun request(method: String, parameters: JsonObject): JsonObject {
            calls.add(method to parameters)
            return when (method) {
                LIST_INVENTORY -> inventory
                NODE_STATUS -> reply()
                NODE_SETUP -> buildJsonObject {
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

    private fun AssistantConsoleModel.stock() = content.value as ConsoleContent.Stock

    @Test
    fun returnReadsOnceOnFreshInventoryAndManualRefreshDropsTheShortcut() = runTest {
        val access = Access()
        val model = access.model(this)
        model.show()
        runCurrent()
        val original = model.stock()
        model.issueSetup(original.owner, node)
        access.inventory = JsonObject(page + ("revision" to JsonPrimitive("b".repeat(64))))
        repeat(2) { model.inventoryAfterSetup(original, ref) }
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
    fun unissuedOrDifferentTargetOperatorAndUnsupportedMethodNeverProbe() = runTest {
        for (case in 0..5) {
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
            if (case == 5) access.operatorId = "new-operator"
            model.inventoryAfterSetup(original, issued)
            runCurrent()
            assertThat(model.stock().match).isNull()
            assertThat(access.calls.none { it.first == NODE_STATUS }).isTrue()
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
            status(null), status("Radio"), status("unknown"), status(""),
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
            assertThat(access.readInventoryMatch(ref, stock)).isNull()
        }
        access.reply = { status("o") }
        val collision = stock.copy(devices = listOf(stock.devices.single().copy(id = "o")))
        assertThat(access.readInventoryMatch(ref, collision)).isNull()
        assertThat(access.readInventoryMatch(ref, stock)?.forStock(stock)).isSameInstanceAs(stock.offers.single())
        assertThat(access.readInventoryMatch(ref, stock.copy(canManage = false))).isNull()
        access.methods -= UPDATE_INVENTORY
        assertThat(access.readInventoryMatch(ref, stock)).isNull()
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
            model.inventoryAfterSetup(shown, ref)
            advanceTimeBy(4_001)
            runCurrent()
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
            model.inventoryAfterSetup(shown, ref)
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
}

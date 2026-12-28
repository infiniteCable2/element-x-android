// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.assistant.api.PairingUpgradeRejected
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

internal fun sampleInventory(manage: Boolean = true) = PersonalInventory(
    "revision-A", manage,
    listOf(Site("s1", "Atelier", true), Site("s2", "Büro", true), Site("s3", "Geteilt", false)),
    listOf(SiteRoom("a", "s1", "Küche"), SiteRoom("b", "s2", "Küche")),
    listOf(
        PersonalDevice("d1", "Lautsprecher", "speaker", "Echo", true, "s1", "a"),
        PersonalDevice("d2", "Lampe", "light", "Test", false, "s3"),
        PersonalDevice("d3", "Steckdose", "switch", "Test", true),
    ),
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PersonalInventoryTest {
    private val revision = "a".repeat(64)
    private val first = """{"revision":"$revision","canManage":true,
        "sites":[{"id":"s","name":"Ort","editable":true}],"rooms":[],"devices":[],"nextOffset":1}"""
    private val last = """{"revision":"$revision","canManage":true,"sites":[],"rooms":[{"id":"a","siteId":"s","name":"Raum"}],"devices":[
        {"id":"d","name":"Lampe","provider":"test","kind":"light","editable":true,"siteId":"s","roomId":"a"}]}"""
    private val stock = sampleInventory()
    private val offered = """{"id":"o","name":"TV","kind":"television","provider":"test"}"""
    private fun offersPage(rows: String, more: String = "") =
        """{"revision":"$revision","canManage":true,"sites":[],"rooms":[],"devices":[],"offers":[$rows]$more}"""
    @Test
    fun delegatedPlacementsRequireBothEndsAndDoNotEnableSiteChanges() = runTest {
        val page = """{"revision":"$revision","canManage":false,"canAccept":true,
            "sites":[{"id":"s","name":"Home","editable":false,"canArrange":true},{"id":"w","name":"Work","editable":false}],
            "rooms":[{"id":"r","name":"Room","siteId":"s"}],"devices":[
            {"id":"d","name":"Lamp","provider":"test","kind":"light","editable":false,"siteId":"s","canArrange":true}]}"""
        val view = Gateway(page).readInventory()
        assertThat(view.canManage).isFalse()
        assertThat(view.canEdit(view.sites.first())).isFalse()
        assertThat(view.canArrangeAt(view.sites.first())).isTrue()
        assertThat(view.canArrangeAt(view.sites.last())).isFalse()
        assertThat(view.parameters(InventoryEdit.Move("d", "s", "r"))["siteId"]).isEqualTo(JsonPrimitive("s"))
        assertThat(view.parameters(InventoryEdit.CreateRoom("s", "Desk"))["action"]).isEqualTo(JsonPrimitive("room.create"))
        for (edit in listOf(
            InventoryEdit.CreateSite("Other"), InventoryEdit.RemoveSite("w"), InventoryEdit.RenameSite("s", "New"),
            InventoryEdit.CreateRoom("w", "Desk"), InventoryEdit.Move("d", null, null), InventoryEdit.Move("d", "w", null),
        )) {
            assertThat(runCatching { view.parameters(edit) }.isFailure).isTrue()
        }
        for (invalid in listOf(
            page.replace(""""canAccept":true""", """"canAccept":false"""),
            page.replace(""""siteId":"s","canArrange"""", """"siteId":"w","canArrange""""),
        )) {
            assertThat(runCatching { Gateway(invalid).readInventory() }.isFailure).isTrue()
        }
    }

    @Test
    fun personalOffersAreSeparateFromManagingLocations() = runTest {
        fun limited(page: String) = page.replace("\"canManage\":true", "\"canManage\":false,\"canAccept\":true")
        val page = limited(offersPage(offered))
        val stock = Gateway(page).readInventory()
        assertThat(stock.canManage).isFalse()
        assertThat(stock.visibleOffers.single().id).isEqualTo("o")
        assertThat(stock.parameters(InventoryEdit.Accept("o")).keys).containsExactly("action", "revision", "deviceId")
        for (edit in listOf(InventoryEdit.Accept("other"), InventoryEdit.CreateSite("Ort"), InventoryEdit.Move("o", null, null))) {
            assertThat(runCatching { stock.parameters(edit) }.isFailure).isTrue()
        }
        for (invalid in listOf(page.replace("false", "true"), limited(first), page.replace("\"canAccept\":true", "\"canAccept\":false"))) {
            assertThat(runCatching { Gateway(invalid).readInventory() }.isFailure).isTrue()
        }
        val paged = limited(offersPage(offered, ",\"nextOffset\":1"))
        assertThat(runCatching { Gateway(paged, offersPage("")).readInventory() }.isFailure).isTrue()
    }

    private fun offersFixture() = requireNotNull(javaClass.getResourceAsStream("/inventory-offers-synthetic.json")).bufferedReader().use { it.readText() }
    private val target = OperatorTarget(UserId("@me:test"), RoomId("!dm:test"), UserId("@bot:test"), DeviceId("G"))

    internal class Gateway(private vararg val pages: String) : AssistantOperatorSession {
        override var operatorId = "operator"
        override var methods = setOf(LIST_INVENTORY, UPDATE_INVENTORY)
        val calls = mutableListOf<Pair<String, JsonObject>>()
        var onRead: Gateway.() -> Unit = {}
        var lost = false
        var denied = false
        override var canRequestPairingAccess = false
        var upgradeScope = "operator.pairing"
        override val pairingRequestScope get() = upgradeScope.takeIf { canRequestPairingAccess }
        var upgradeCalls = 0
        var upgrade: () -> Unit = { error("Unexpected upgrade") }

        override suspend fun requestPairingAccess() {
            upgradeCalls++
            upgrade()
        }

        override suspend fun request(method: String, parameters: JsonObject): JsonObject {
            calls.add(method to parameters)
            if (method == UPDATE_INVENTORY) {
                if (lost) error("Lost reply")
                if (denied) throw InventoryUpdateDenied()
                return JsonObject(mapOf("ok" to JsonPrimitive(true)))
            }
            if (method == LIST_INVENTORY) onRead()
            return Json.parseToJsonElement(pages[calls.count { it.first != UPDATE_INVENTORY } - 1]) as JsonObject
        }
    }

    internal companion object {
        suspend fun grantsProjection(): PersonalInventory {
            val stream = requireNotNull(PersonalInventoryTest::class.java.getResourceAsStream("/inventory-agent-grants-synthetic.json"))
            return Gateway(stream.bufferedReader().use { it.readText() }).readInventory()
        }
    }

    @Test
    fun inventoryReadsOnlyRecognisedPathHintsWithoutChangingTheRevision() = runTest {
        val paths = listOf("\"stationary\"", "\"mobile\"", "\"unavailable\"", "\"unknown\"", "true", "{}", "null")
        val gateway = Gateway(*paths.map { path ->
            val device = """{"id":"d","name":"TV","kind":"television","provider":"test","editable":false,"agentGrants":["read"],"statusPath":$path}"""
            offersPage(offered).replace("\"devices\":[]", "\"devices\":[$device]")
        }.toTypedArray())
        val inventories = paths.map { gateway.readInventory() }
        assertThat(inventories.map { it.revision }.distinct()).containsExactly(revision)
        assertThat(inventories.map { it.devices.single().statusPath })
            .containsExactly(StatusPath.Stationary, StatusPath.Mobile, StatusPath.Unavailable, null, null, null, null).inOrder()
        assertThat(gateway.calls.map { it.first }.distinct()).containsExactly(LIST_INVENTORY)
    }

    @Test
    fun equivalentUnicodeNamesKeepDistinctLabelsAndLegacyOccupancy() {
        val home = "Küche"
        val equivalent = "Ku\u0308che"
        val view = stock.copy(
            sites = listOf(Site("s1", home, true), Site("s2", equivalent, true)),
            rooms = listOf(SiteRoom("a", "s1", home)),
            devices = listOf(PersonalDevice("d", home, "speaker", "Echo", true, "s1", room = equivalent.uppercase())),
            offers = listOf(DeviceOffer("o", equivalent, "speaker", "Echo")),
        )
        assertThat(view.display(view.sites.first())).isEqualTo("$home · s1")
        assertThat(view.display(view.sites.last())).isEqualTo("$equivalent · s2")
        assertThat(view.display(view.devices.single())).isEqualTo("$home · d")
        assertThat(view.display(view.offers.single())).isEqualTo("$equivalent · o")
        assertThat(view.emptyRoom(view.rooms.single())).isFalse()
        assertThat(runCatching { view.parameters(InventoryEdit.RemoveRoom("a")) }.isFailure).isTrue()
    }

    @Test
    fun roomLabelsUseTheSiteAndDoNotConfuseDecoratedNamesWithRealIds() {
        val rooms = listOf(
            SiteRoom("a", "s1", "Küche"),
            SiteRoom("b", "s1", "KÜCHE"),
            SiteRoom("c", "s1", "Küche · a"),
            SiteRoom("e", "s1", "Haus · Garten"),
            SiteRoom("d", "s2", "Küche"),
        )
        val view = stock.copy(rooms = rooms)
        assertThat(rooms.map { view.display(it, "Ohne Raum") })
            .containsExactly("Küche · a", "KÜCHE · b", "Küche · a · c", "Haus · Garten", "Küche").inOrder()
    }

    @Test
    fun inventoryNamesRespectGatewayFormattingAndTemplateRestrictions() {
        for (invalid in listOf("Büro\u200B", "A\u00ADB", "\${HOME}")) {
            assertThat(validInventoryName(invalid)).isFalse()
            assertThat(runCatching { stock.parameters(InventoryEdit.CreateSite(invalid)) }.isFailure).isTrue()
        }
        assertThat(validInventoryName("Büro 🚘")).isTrue()
    }

    @Test
    fun siteWithPendingOfferCannotBeRemovedBeforeAcceptance() = runTest {
        val assigned = offered.dropLast(1) + ""","siteId":"s"}"""
        val stock = Gateway(first, offersPage(assigned)).readInventory()
        assertThat(stock.emptySite("s")).isFalse()
        assertThat(runCatching { stock.parameters(InventoryEdit.RemoveSite("s")) }.exceptionOrNull())
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(stock.parameters(InventoryEdit.Accept("o"))["deviceId"]).isEqualTo(JsonPrimitive("o"))

        val unassigned = Gateway(first, offersPage(offered)).readInventory()
        assertThat(unassigned.emptySite("s")).isTrue()
        assertThat(unassigned.parameters(InventoryEdit.RemoveSite("s"))["siteId"]).isEqualTo(JsonPrimitive("s"))
    }

    @Test
    fun gatewayFixtureReportsOnlyTheAssignedAgentAcrossPausedDevicesAndOffers() = runTest {
        val stock = grantsProjection()
        val tv = stock.devices.single { it.id == "tv" }
        assertThat(tv.placementPending).isTrue()
        assertThat(tv.agentGrants).containsExactlyElementsIn(AgentGrant.entries)
        assertThat(stock.devices.single { it.id == "lamp" }.agentGrants).containsExactly(AgentGrant.Read)
        val offer = stock.offers.single()
        assertThat(offer.id).isEqualTo("sample")
        assertThat(offer.agentGrants).containsExactly(AgentGrant.Read, AgentGrant.Control)
        assertThat(stock.parameters(InventoryEdit.Accept(offer.id)).keys).containsExactly("action", "revision", "deviceId")
    }

    @Test
    fun invalidOrMissingAgentGrantsNeverImplyPermissionOrHideThePlacementWarning() = runTest {
        for (invalid in listOf(
            null, "null", "true", "\"read\"", "{}", "[1]", "[false]", "[null]", "[{}]", "[\"READ\"]", "[\"read\",\"read\"]",
            "[\"control\",\"unknown\"]", "[\"read\",\"observe\",\"control\",\"guide\",\"other\"]",
        )) {
            val field = invalid?.let { ""","agentGrants":$it""" }.orEmpty()
            val device = """{"id":"d","name":"TV","kind":"television","provider":"test","placementPending":true,"editable":false$field}"""
            val page = offersPage(offered.dropLast(1) + field + "}").replace("\"devices\":[]", "\"devices\":[$device]")
            val view = Gateway(page).readInventory()
            assertThat(view.devices.single().placementPending).isTrue()
            assertThat(view.devices.single().agentGrants).isNull()
            assertThat(view.offers.single().agentGrants).isNull()
        }
    }

    @Test
    fun offerAndDevicePermissionsAreIndependentOfManagementAndNeverSentBack() = runTest {
        val device = """{"id":"d","name":"TV","kind":"television","provider":"test","editable":true,"agentGrants":[]}"""
        val offer = offered.dropLast(1) + ""","agentGrants":["guide","control","observe","read"]}"""
        val page = offersPage(offer).replace("\"devices\":[]", "\"devices\":[$device]")
        val view = Gateway(page).readInventory()
        assertThat(view.devices.single().agentGrants).isEmpty()
        assertThat(view.offers.single().agentGrants).containsExactlyElementsIn(AgentGrant.entries)
        assertThat(view.parameters(InventoryEdit.Accept("o"))).isEqualTo(
            Json.parseToJsonElement("""{"action":"device.accept","deviceId":"o","revision":"$revision"}"""),
        )
        assertThat(view.parameters(InventoryEdit.Move("d", null, null))).isEqualTo(
            Json.parseToJsonElement("""{"action":"device.move","deviceId":"d","revision":"$revision"}"""),
        )
        val readOnly = view.copy(canManage = false)
        assertThat(runCatching { readOnly.parameters(InventoryEdit.Accept("o")) }.isFailure).isTrue()
    }

    @Test
    fun gatewayPlacementFlagDescribesOnlyTheMovedDeviceAndIsNeverWrittenBack() = runTest {
        val raw = requireNotNull(javaClass.getResourceAsStream("/inventory-placement-synthetic.json")).bufferedReader().use { it.readText() }
        val view = Gateway(raw).readInventory()
        val tv = view.devices.single { it.id == "tv" }
        val lamp = view.devices.single { it.id == "lamp" }
        assertThat(tv.siteId).isEqualTo("holiday")
        assertThat(tv.placementPending).isTrue()
        assertThat(lamp.roomId).isEqualTo("living")
        assertThat(lamp.placementPending).isFalse()
        assertThat(view.canMove(tv)).isTrue()
        assertThat(view.copy(canManage = false).canMove(tv)).isFalse()
        val move = view.parameters(InventoryEdit.Move(tv.id, "home", "living"))
        val expected = """{"revision":"${view.revision}","action":"device.move","deviceId":"tv","siteId":"home","roomId":"living"}"""
        assertThat(move).isEqualTo(Json.parseToJsonElement(expected))
    }

    @Test
    fun optionalPlacementFlagIsStrictAndCanBeClearedOnRefresh() = runTest {
        fun withFlag(value: String) = last.replace("\"id\":\"d\"", "\"id\":\"d\",\"placementPending\":$value")
        val gateway = Gateway(first, withFlag("true"), first, withFlag("false"), first, last)
        assertThat(gateway.readInventory().devices.single().placementPending).isTrue()
        assertThat(gateway.readInventory().devices.single().placementPending).isFalse()
        assertThat(gateway.readInventory().devices.single().placementPending).isFalse()
        for (invalid in listOf("0", "1", "null", "\"true\"", "\"false\"", "[]", "{}")) {
            assertThat(runCatching { Gateway(first, withFlag(invalid)).readInventory() }.isFailure).isTrue()
        }
    }

    @Test
    fun gatewayOffersAreSeparateAndOnlyAcceptedByExactIdentity() = runTest {
        val stock = Gateway(offersFixture()).readInventory()
        assertThat(stock.devices.map { it.id }).containsExactly("lamp")
        assertThat(stock.offers).containsExactly(
            DeviceOffer("tv", "Google TV", "television", "google-tv", "home"),
            DeviceOffer("receiver", "Denon", "media_receiver", "denon"),
        ).inOrder()
        for (offer in stock.offers) {
            val edit = InventoryEdit.Accept(offer.id)
            val expected = """{"revision":"${stock.revision}","action":"device.accept","deviceId":"${offer.id}"}"""
            assertThat(stock.parameters(edit)).isEqualTo(Json.parseToJsonElement(expected))
            assertThat(runCatching { stock.copy(canManage = false).parameters(edit) }.isFailure).isTrue()
            assertThat(runCatching { stock.parameters(InventoryEdit.Move(offer.id, null, null)) }.isFailure).isTrue()
        }
        for (id in listOf("lamp", "Google TV", "unknown")) {
            assertThat(runCatching { stock.parameters(InventoryEdit.Accept(id)) }.isFailure).isTrue()
        }
    }

    @Test
    fun offersOnLaterPagesKeepTheirRevisionAndDuplicatesFailAcrossPages() = runTest {
        val second = last.dropLast(1) + ""","nextOffset":3}"""
        val third = offersPage(offered, ""","nextOffset":4""")
        val end = offersPage(offered.replace("\"o\"", "\"b\""))
        val gateway = Gateway(first, second, third, end)
        val view = gateway.readInventory()
        assertThat(view.offers.map { view.display(it) }).containsExactly("TV · o", "TV · b").inOrder()
        assertThat(gateway.calls.last().second).isEqualTo(Json.parseToJsonElement("""{"offset":4,"revision":"$revision"}"""))
        for (page in listOf(offersPage(offered), last, end.replace(revision, "f".repeat(64)), first)) {
            assertThat(runCatching { Gateway(first, second, third, page).readInventory() }.isFailure).isTrue()
        }
    }

    @Test
    fun invalidOrUnauthorisedOffersFailClosed() = runTest {
        val data = offersFixture()
        for (page in listOf(
            data.replace("\"tv\"", "\"lamp\""), data.replace("\"receiver\"", "\"tv\""), data.replace("true", "false"),
            offersPage(offered.dropLast(1) + ""","siteId":"other"}"""),
            offersPage(offered).replace("\"test\"", "null"), offersPage("").replace("\"offers\":[]", "\"offers\":null"),
        )) {
            assertThat(runCatching { Gateway(page).readInventory() }.isFailure).isTrue()
        }
        val readOnly = Gateway(data).apply { methods = setOf(LIST_INVENTORY) }
        assertThat(runCatching { readOnly.readInventory() }.isFailure).isTrue()
        assertThat(Gateway(first, last).readInventory().offers).isEmpty()
        assertThat(Gateway(offersPage("")).readInventory().offers).isEmpty()
    }

    @Test
    fun acceptReadsBackOnceEvenAfterLostReplyAndStaleClick() = runTest {
        val after = """{"revision":"${"b".repeat(64)}","canManage":true,"sites":[],"rooms":[],
            "devices":[{"id":"o","name":"TV","kind":"television","provider":"test","editable":false}]}"""
        for (lost in listOf(true, false)) {
            val gateway = Gateway(offersPage(offered), after)
            gateway.lost = lost
            val access = Access(gateway)
            val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(false), this)
            model.show()
            runCurrent()
            val shown = model.content.value as ConsoleContent.Stock
            val edit = InventoryEdit.Accept("o")
            repeat(2) { model.updateInventory(shown, edit) }
            runCurrent()
            model.updateInventory(shown, edit)
            runCurrent()
            val refreshed = model.content.value as ConsoleContent.Stock
            assertThat(refreshed.notice).isEqualTo(if (lost) InventoryNotice.Unconfirmed else null)
            assertThat(refreshed.inventory.offers).isEmpty()
            assertThat(refreshed.inventory.devices.single().id).isEqualTo("o")
            assertThat(gateway.calls.map { it.first }).containsExactly(LIST_INVENTORY, UPDATE_INVENTORY, LIST_INVENTORY).inOrder()
        }
    }

    @Test
    fun inventoryPageCannotSkipAnEntryBeforeAnOffer() = runTest {
        val gateway = Gateway(first.replace("\"nextOffset\":1", "\"nextOffset\":2"), offersPage(offered))
        assertThat(runCatching { gateway.readInventory() }.isFailure).isTrue()
        assertThat(gateway.calls).hasSize(1)
    }

    @Test
    fun inventoryPageCannotRepeatAnOffsetInsideTheCurrentBatch() = runTest {
        val second = last.dropLast(1) + ""","nextOffset":2}"""
        val gateway = Gateway(first, second, offersPage(offered))
        assertThat(runCatching { gateway.readInventory() }.isFailure).isTrue()
        assertThat(gateway.calls).hasSize(2)
    }

    @Test
    fun inventoryPageCannotEndWithAnEmptyContinuation() = runTest {
        val empty = offersPage("")
        assertThat(Gateway(empty).readInventory().devices).isEmpty()
        assertThat(runCatching { Gateway(first, empty).readInventory() }.isFailure).isTrue()
    }

    @Test
    fun pageReadStopsImmediatelyIfTheOperatorOrReadAccessChanges() = runTest {
        for (replacement in listOf(true, false)) {
            val gateway = Gateway(first, last).apply {
                onRead = {
                    if (calls.size == 1) {
                        if (replacement) operatorId = "replacement" else methods = setOf(UPDATE_INVENTORY)
                    }
                }
            }
            val access = Access(gateway)
            val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(false), this)
            model.show()
            runCurrent()
            assertThat(model.content.value).isEqualTo(ConsoleContent.InventoryUnavailable)
            assertThat(gateway.calls.map { it.first }).containsExactly(LIST_INVENTORY)
        }
    }

    @Test
    fun lastPageCannotAddOrRemoveEditingRightsForEarlierRows() = runTest {
        val read = setOf(LIST_INVENTORY)
        val edit = read + UPDATE_INVENTORY
        for ((initial, changed) in listOf(read to edit, edit to read)) {
            val gateway = Gateway(first, last, first, last).apply {
                methods = initial
                onRead = { if (calls.size == 2) methods = changed }
            }
            val access = Access(gateway)
            val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(false), this)
            model.show()
            runCurrent()
            assertThat(model.content.value).isEqualTo(ConsoleContent.InventoryUnavailable)
            model.show()
            runCurrent()
            assertThat((model.content.value as ConsoleContent.Stock).inventory.canManage).isEqualTo(UPDATE_INVENTORY in changed)
            assertThat(gateway.calls.map { it.first }).containsExactlyElementsIn(List(4) { LIST_INVENTORY })
            assertThat(gateway.calls[2].second).isEmpty()
        }
    }

    @Test
    fun twoPagesStayBoundToRevisionAndPreserveOpaqueIds() = runTest {
        val gateway = Gateway(first, last)
        val result = gateway.readInventory()
        assertThat(gateway.calls[0].second).isEmpty()
        assertThat(gateway.calls[1].second).isEqualTo(Json.parseToJsonElement("""{"offset":1,"revision":"$revision"}"""))
        assertThat(result.room(result.devices.single().roomId)?.name).isEqualTo("Raum")
        assertThat(result.canManage).isTrue()
    }

    @Test
    fun incompleteOrMismatchedPagesFailAsAUnit() = runTest {
        for (page in listOf(
            last.replace(revision, "b".repeat(64)), last.replace(revision, "short"), last.replace("true", "false"), last.replace(""""s"""", """"missing""""),
            last.replace(""""roomId":"a"""", """"roomId":"other""""), first, last.replace("true", """"true""""),
            last.replace("rooms", "bad"), last.replace("Raum", "a".repeat(49)),
        )) {
            assertThat(runCatching { Gateway(first, page).readInventory() }.isFailure).isTrue()
        }
    }

    @Test
    fun missingScopeDisablesEveryMutationAndNeverListsWithoutRead() = runTest {
        val gateway = Gateway(first, last)
        gateway.methods = setOf(LIST_INVENTORY)
        assertThat(gateway.readInventory().canManage).isFalse()
        gateway.methods = setOf(UPDATE_INVENTORY)
        assertThat(runCatching { gateway.readInventory() }.isFailure).isTrue()
        assertThat(gateway.calls).hasSize(2)
    }

    @Test
    fun offeredRoomsStayOccupiedUntilAcceptanceAndDoNotBlockAnUnrelatedRoom() = runTest {
        val places = first.replace("\"rooms\":[]", """"rooms":[{"id":"a","siteId":"s","name":"Raum"}]""")
            .replace("\"nextOffset\":1", "\"nextOffset\":2")
        for (reference in listOf(""""roomId":"a"""", """"room":"Raum"""")) {
            val item = offered.dropLast(1) + ""","siteId":"s",$reference}"""
            val view = Gateway(places, offersPage(item)).readInventory()
            assertThat(view.emptyRoom(view.rooms.single())).isFalse()
            for (edit in listOf(InventoryEdit.RemoveRoom("a"), InventoryEdit.RenameRoom("a", "Flur"))) {
                assertThat(runCatching { view.parameters(edit) }.isFailure).isTrue()
            }
            assertThat(view.parameters(InventoryEdit.Accept("o")).keys).containsExactly("action", "revision", "deviceId")
        }
        val empty = Gateway(places, offersPage(offered)).readInventory()
        assertThat(empty.emptyRoom(empty.rooms.single())).isTrue()
        val legacy = stock.copy(offers = listOf(DeviceOffer("o", "TV", "television", "test", "s1", room = "KÜCHE")))
        assertThat(legacy.emptyRoom(stock.rooms.last())).isTrue()
        assertThat(legacy.parameters(InventoryEdit.RemoveRoom("b"))["roomId"]).isEqualTo(JsonPrimitive("b"))
    }

    @Test
    fun aRoomReferencedOnlyByNameStaysProtectedUntilTheDeviceIsAssignedById() {
        val lamp = stock.devices.first().copy(roomId = null, room = "KÜCHE")
        val view = stock.copy(devices = listOf(lamp))
        assertThat(runCatching { view.parameters(InventoryEdit.RenameRoom("a", "Flur")) }.isFailure).isTrue()
        assertThat(view.parameters(InventoryEdit.Move(lamp.id, "s1", "a"))["roomId"]).isEqualTo(JsonPrimitive("a"))
        assertThat(view.parameters(InventoryEdit.RenameRoom("b", "Flur"))["name"]).isEqualTo(JsonPrimitive("Flur"))
    }

    @Test
    fun offeredRoomsRejectBrokenPlacementAndAmbiguousFields() = runTest {
        val places = first.replace("\"rooms\":[]", """"rooms":[{"id":"a","siteId":"s","name":"Raum"}]""")
            .replace("\"nextOffset\":1", "\"nextOffset\":2")
        for (fields in listOf(
            """"siteId":"s","roomId":"missing"""", """"roomId":"a"""", """"room":"Raum"""",
            """"siteId":"s","room":"Other"""", """"siteId":"s","roomId":"a","room":"Raum"""",
        )) {
            val item = offered.dropLast(1) + ",$fields}"
            assertThat(runCatching { Gateway(places, offersPage(item)).readInventory() }.isFailure).isTrue()
        }
    }

    @Test
    fun exactMutationsUseOnlyRevisionAndScopedKeys() {
        val commands = mapOf(
            InventoryEdit.CreateSite(" A ") to """"action":"site.create","name":"A"""",
            InventoryEdit.RenameSite("s1","B") to """"action":"site.rename","siteId":"s1","name":"B"""",
            InventoryEdit.RemoveSite("s2") to """"action":"site.remove","siteId":"s2"""",
            InventoryEdit.CreateRoom("s1","C") to """"action":"room.create","siteId":"s1","name":"C"""",
            InventoryEdit.RenameRoom("a","D") to """"action":"room.rename","roomId":"a","name":"D"""",
            InventoryEdit.RemoveRoom("b") to """"action":"room.remove","roomId":"b"""",
            InventoryEdit.Move("d1","s2","b") to """"action":"device.move","deviceId":"d1","siteId":"s2","roomId":"b"""",
            InventoryEdit.Move("d1",null,null) to """"action":"device.move","deviceId":"d1"""",
        )
        for ((edit, fields) in commands) {
            val view = if (edit is InventoryEdit.RemoveSite) stock.copy(rooms = emptyList()) else stock
            assertThat(view.parameters(edit)).isEqualTo(Json.parseToJsonElement("""{"revision":"revision-A",$fields}"""))
            assertThat(runCatching { view.copy(canManage = false).parameters(edit) }.isFailure).isTrue()
        }
    }

    @Test
    fun readOnlyOccupiedInvalidAndForeignDestinationsAreRejected() {
        for (edit in listOf(
            InventoryEdit.CreateSite("  "), InventoryEdit.CreateSite("🚘".repeat(25)), InventoryEdit.CreateSite("x\ny"),
            InventoryEdit.RenameSite("s3", "C"), InventoryEdit.RemoveSite("s2"), InventoryEdit.RemoveRoom("a"),
            InventoryEdit.CreateRoom("s3","Z"), InventoryEdit.Move("d1","s1","b"), InventoryEdit.Move("d2",null,null),
            InventoryEdit.Move("d1","s3",null), InventoryEdit.Move("d1",null,"a"),
        )) {
            assertThat(runCatching { stock.parameters(edit) }.isFailure).isTrue()
        }
        assertThat(validInventoryName("🚘".repeat(24))).isTrue()
    }

    @Test
    fun groupingIncludesUnassignedWithoutInventingLocations() {
        assertThat(stock.grouped(null).map { it.site?.id }).containsExactly("s1", "s3", null).inOrder()
        assertThat(stock.grouped(LocationFilter(null)).single().devices.single().id).isEqualTo("d3")
        assertThat(stock.grouped(LocationFilter("s2"))).isEmpty()
    }

    @Test
    fun locationStateIsScopedAndRevocationResetsFilter() {
        val sessions = InventorySessions()
        val nav = sessions.navigation(SetupOffer(target, "operator"), false)
        nav.select(LocationFilter("s1"))
        val state = nav.list
        nav.open(DevicePage.Places)
        assertThat(nav.back()).isTrue()
        assertThat(sessions.navigation(SetupOffer(target,"operator"), false).list).isSameInstanceAs(state)
        nav.reconcile(stock.copy(sites = emptyList()))
        assertThat(nav.filter).isNull()
        nav.select(LocationFilter("s1"))
        assertThat(sessions.navigation(SetupOffer(target, "other"), false).filter).isNull()
        assertThat(sessions.navigation(SetupOffer(target.copy(account = UserId("@b:test")), "other"), false)).isNotSameInstanceAs(nav)
    }

    @Test
    fun gatewayProjectorKeepsRoomIdLegacyRoomAndUnassignedDeviceDistinct() = runTest {
        val raw = requireNotNull(javaClass.getResourceAsStream("/inventory-synthetic.json")).bufferedReader().use { it.readText() }
        val view = Gateway(raw).readInventory()
        assertThat(view.grouped(null).map { it.site?.name }).containsExactly("Zuhause", "Cupra Born", null).inOrder()
        assertThat(view.site("holiday")?.name).isEqualTo("Ferienhaus")
        val charger = view.devices.single { it.id == "charger" }
        assertThat(view.room(charger.roomId)?.name).isEqualTo("Garage")
        val tv = view.devices.single { it.id == "tv" }
        assertThat(tv.roomId).isNull()
        assertThat(tv.room).isEqualTo("Wohnzimmer")
        assertThat(view.grouped(LocationFilter(null)).single().devices.single().name).isEqualTo("Leselampe")
        assertThat(view.devices.single { it.id == "camera" }.roomId).isNull()
    }

    @Test
    fun identicalSiteNamesDoNotMergeIdentities() {
        val view = stock.copy(sites = stock.sites.map { it.copy(name = "Zuhause") })
        assertThat(view.sites.map { view.display(it) }.distinct()).hasSize(3)
        assertThat(view.grouped(LocationFilter("s1")).single().devices.single().id).isEqualTo("d1")
    }

    @Test
    fun aSinglePendingPairingOpensOnlyItsVerifiedOwnerRequestAndDevice() = runTest {
        val response = """{"paired":[],"pending":[{"nodeId":"unit","requestId":"one","displayName":"Speaker"}]}"""
        val expected = ConsolePage.PairRequest("one", "Node", "unit")
        for (page in listOf(expected, expected.copy(owner = "Device"), expected.copy(request = "two"), expected.copy(id = "other"))) {
            val gateway = Gateway(response).apply { methods = setOf("node.pair.list") }
            val access = Access(gateway)
            val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, page, this)
            model.show()
            runCurrent()
            if (page == expected) {
                assertThat((model.content.value as ConsoleContent.Device).device.name).isEqualTo("Speaker")
            } else {
                assertThat(model.content.value).isEqualTo(ConsoleContent.Unavailable)
            }
            assertThat(gateway.calls.map { it.first }).containsExactly("node.pair.list")
        }
    }

    private inner class Access(val gateway: Gateway) : AssistantOperatorAccess {
        var current = target
        override suspend fun currentTarget(account: UserId) = current
        override suspend fun isPaired(target: OperatorTarget) = true
        override suspend fun publicIdentity(target: OperatorTarget) = error("No pairing")
        override suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean) = error("No pairing")
        override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T = action(gateway)
    }

    private fun restrictedGateway() = Gateway(offersPage(""), offersPage(offered)).apply {
        methods = setOf(LIST_INVENTORY)
        canRequestPairingAccess = true
    }

    @Test
    fun gatewayUpgradeRequiresTheOperatorThatOpenedTheScreen() = runTest {
        val gateway = restrictedGateway()
        val access = Access(gateway)
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Devices, this)
        model.show()
        runCurrent()
        val shown = model.content.value as ConsoleContent.Devices
        assertThat(shown.canUpgrade).isTrue()
        assertThat(shown.offer).isNull()
        gateway.operatorId = "replacement"
        model.requestPairingAccess(shown)
        runCurrent()
        assertThat(gateway.upgradeCalls).isEqualTo(0)
        assertThat(model.content.value).isEqualTo(ConsoleContent.UpgradeUnconfirmed)
    }

    @Test
    fun gatewayUpgradeNeverLoadsAnotherOperatorsDevicesAfterApproval() = runTest {
        val gateway = restrictedGateway()
        val access = Access(gateway)
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Devices, this)
        model.show()
        runCurrent()
        gateway.upgrade = {
            gateway.operatorId = "replacement"
            gateway.methods = setOf("node.pair.list")
            gateway.canRequestPairingAccess = false
        }
        model.requestPairingAccess(model.content.value)
        runCurrent()
        assertThat(gateway.upgradeCalls).isEqualTo(1)
        assertThat(gateway.calls).isEmpty()
        assertThat(model.content.value).isEqualTo(ConsoleContent.Unavailable)
    }

    @Test
    fun gatewayUpgradeIsUnavailableWithoutAnOperatorAndNeverRetriedOnStaleClicks() = runTest {
        val gateway = Gateway("""{"pending":[],"paired":[]}""").apply {
            methods = emptySet()
            operatorId = ""
            canRequestPairingAccess = true
        }
        val access = Access(gateway)
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Devices, this)
        model.show()
        runCurrent()
        val unbound = model.content.value as ConsoleContent.Devices
        assertThat(unbound.canUpgrade).isFalse()
        model.requestPairingAccess(unbound)
        runCurrent()
        assertThat(gateway.upgradeCalls).isEqualTo(0)

        gateway.operatorId = "operator"
        model.show()
        runCurrent()
        val shown = model.content.value as ConsoleContent.Devices
        gateway.upgrade = {
            gateway.methods = setOf("node.pair.list", NODE_SETUP)
            gateway.canRequestPairingAccess = false
        }
        repeat(2) { model.requestPairingAccess(shown) }
        runCurrent()
        model.requestPairingAccess(shown)
        runCurrent()
        val updated = model.content.value as ConsoleContent.Devices
        assertThat(updated.canUpgrade).isFalse()
        assertThat(updated.offer?.operator).isEqualTo("operator")
        assertThat(gateway.upgradeCalls).isEqualTo(1)
        assertThat(gateway.calls.map { it.first }).containsExactly("node.pair.list")
    }

    @Test
    fun deviceDecisionCannotSwitchOperatorsOrReuseAnOldScreen() = runTest {
        val list = """{"paired":[],"pending":[{"nodeId":"unit","requestId":"one","displayName":"Speaker"}]}"""
        for (change in listOf("operator", "refresh", "room", "unchanged")) {
            val gateway = Gateway(list, list, list, list).apply { methods = setOf("node.pair.list", "node.pair.approve") }
            val access = Access(gateway)
            val model = AssistantConsoleModel(
                access, AssistantInbox(access), target.account, target, ConsolePage.PairRequest("one", "Node", "unit"), this,
            )
            model.show()
            runCurrent()
            val device = (model.content.value as ConsoleContent.Device).device
            when (change) {
                "operator" -> gateway.operatorId = "replacement"
                "refresh" -> model.show()
                "room" -> access.current = target.copy(room = RoomId("!other:test"))
            }
            runCurrent()
            model.changeDevice(device, DeviceOperation.Approve)
            runCurrent()
            val calls = gateway.calls.map { it.first }
            when (change) {
                "unchanged" -> assertThat(calls).containsExactly("node.pair.list", "node.pair.list", "node.pair.approve", "node.pair.list").inOrder()
                "refresh" -> assertThat(calls).containsExactly("node.pair.list", "node.pair.list")
                else -> assertThat(calls).containsExactly("node.pair.list")
            }
        }
    }

    @Test
    fun upgradeReadsTheSameInventoryExactlyOnceAndRejectsStaleClicks() = runTest {
        val gateway = restrictedGateway()
        gateway.upgrade = {
            gateway.methods = setOf(LIST_INVENTORY, UPDATE_INVENTORY)
            gateway.canRequestPairingAccess = false
        }
        val access = Access(gateway)
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(false), this)
        model.show()
        runCurrent()
        val shown = model.content.value as ConsoleContent.Stock
        assertThat(shown.canUpgrade).isTrue()
        assertThat(gateway.upgradeCalls).isEqualTo(0)
        repeat(2) { model.requestPairingAccess(shown) }
        assertThat(model.content.value).isEqualTo(ConsoleContent.WaitingForOwner)
        runCurrent()
        model.requestPairingAccess(shown)
        runCurrent()
        val refreshed = model.content.value as ConsoleContent.Stock
        assertThat(refreshed.canUpgrade).isFalse()
        assertThat(refreshed.inventory.offers.single().id).isEqualTo("o")
        assertThat(gateway.upgradeCalls).isEqualTo(1)
        assertThat(gateway.calls.map { it.first }).containsExactly(LIST_INVENTORY, LIST_INVENTORY)
    }

    @Test
    fun changingOperatorTargetOrUpgradeCapabilityStopsTheRequest() = runTest {
        for (change in 0..4) {
            val gateway = restrictedGateway()
            if (change == 4) gateway.upgradeScope = MatrixOperatorConnection.PERSONAL_PAIRING
            val access = Access(gateway)
            val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(false), this)
            model.show()
            runCurrent()
            val shown = model.content.value as ConsoleContent.Stock
            when (change) {
                0 -> gateway.operatorId = "other"
                1 -> access.current = target.copy(room = RoomId("!other:test"))
                3 -> gateway.upgradeScope = MatrixOperatorConnection.PERSONAL_PAIRING
                4 -> gateway.upgradeScope = "operator.pairing"
                else -> gateway.canRequestPairingAccess = false
            }
            model.requestPairingAccess(shown)
            runCurrent()
            assertThat(gateway.upgradeCalls).isEqualTo(0)
            assertThat(model.content.value).isEqualTo(ConsoleContent.UpgradeUnconfirmed)
        }
    }

    @Test
    fun anotherOperatorCannotReceiveOffersAfterApproval() = runTest {
        val gateway = restrictedGateway()
        val access = Access(gateway)
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(false), this)
        model.show()
        runCurrent()
        gateway.upgrade = {
            gateway.operatorId = "other"
            gateway.methods = setOf(LIST_INVENTORY, UPDATE_INVENTORY)
            gateway.canRequestPairingAccess = false
        }
        model.requestPairingAccess(model.content.value as ConsoleContent.Stock)
        runCurrent()
        assertThat(model.content.value).isEqualTo(ConsoleContent.InventoryUnavailable)
        assertThat(gateway.upgradeCalls).isEqualTo(1)
        assertThat(gateway.calls).hasSize(1)
    }

    @Test
    fun noAutomaticRetryAfterDenialOrLostReply() = runTest {
        for (denied in listOf(true, false)) {
            val gateway = restrictedGateway()
            val access = Access(gateway)
            val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(false), this)
            model.show()
            runCurrent()
            gateway.upgrade = { if (denied) throw PairingUpgradeRejected() else error("Lost reply") }
            model.requestPairingAccess(model.content.value as ConsoleContent.Stock)
            runCurrent()
            assertThat(model.content.value).isEqualTo(if (denied) ConsoleContent.UpgradeRejected else ConsoleContent.UpgradeUnconfirmed)
            assertThat(gateway.upgradeCalls).isEqualTo(1)
            assertThat(gateway.calls).hasSize(1)
        }
    }

    @Test
    fun removalDenialIsDistinctFromTimeoutAndOtherEdits() = runTest {
        val empty = """{"revision":"$revision","canManage":true,"sites":[{"id":"s","name":"Ort","editable":true}],"rooms":[],"devices":[]}"""
        for ((edit, expected) in listOf(
            InventoryEdit.RemoveSite("s") to InventoryNotice.SiteRemovalDenied,
            InventoryEdit.RenameSite("s", "Neu") to InventoryNotice.ChangeDenied,
            InventoryEdit.RemoveSite("s") to InventoryNotice.Unconfirmed,
        )) {
            val gateway = Gateway(empty, empty, empty)
            gateway.lost = expected == InventoryNotice.Unconfirmed
            gateway.denied = !gateway.lost
            val access = Access(gateway)
            val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(true), this)
            model.show()
            runCurrent()
            val stock = model.content.value as ConsoleContent.Stock
            repeat(2) { model.updateInventory(stock, edit) }
            runCurrent()
            val refreshed = model.content.value as ConsoleContent.Stock
            assertThat(refreshed.notice).isEqualTo(expected)
            assertThat(refreshed.inventory.site("s")).isNotNull()
            assertThat(gateway.calls.map { it.first }).containsExactly(LIST_INVENTORY, UPDATE_INVENTORY, LIST_INVENTORY).inOrder()
            model.show()
            runCurrent()
            assertThat((model.content.value as ConsoleContent.Stock).notice).isNull()
        }
    }

    @Test
    fun lostWriteIsReadBackExactlyOnceAndDoubleTapIgnored() = runTest {
        for (lost in listOf(true, false)) {
            val gateway = Gateway(first, last, first, last)
            gateway.lost = lost
            val access = Access(gateway)
            val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(false), this)
            model.show()
            runCurrent()
            val shown = model.content.value as ConsoleContent.Stock
            repeat(2) { model.updateInventory(shown, InventoryEdit.CreateSite("Neu")) }
            runCurrent()
            assertThat((model.content.value as ConsoleContent.Stock).notice).isEqualTo(if (lost) InventoryNotice.Unconfirmed else null)
            assertThat(gateway.calls.map { it.first }).containsExactly(
                LIST_INVENTORY, LIST_INVENTORY, UPDATE_INVENTORY, LIST_INVENTORY, LIST_INVENTORY,
            ).inOrder()
        }
    }

    @Test
    fun interruptedReadbackKeepsTheOriginalDecisionWithoutAnotherWrite() = runTest {
        for (denied in listOf(true, false)) {
            val gateway = Gateway(first, last, first, "{}", first, last, first, last)
            gateway.denied = denied
            gateway.lost = !denied
            val access = Access(gateway)
            val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(false), this)
            model.show()
            runCurrent()
            val stock = model.content.value as ConsoleContent.Stock
            model.updateInventory(stock, InventoryEdit.CreateSite("Test"))
            runCurrent()
            assertThat(model.content.value is ConsoleContent.Stock).isFalse()
            assertThat(gateway.calls).hasSize(5)

            model.show()
            runCurrent()
            val fresh = model.content.value as ConsoleContent.Stock
            assertThat(fresh.notice).isEqualTo(if (denied) InventoryNotice.ChangeDenied else InventoryNotice.Unconfirmed)
            model.show()
            runCurrent()
            assertThat((model.content.value as ConsoleContent.Stock).notice).isNull()
            assertThat(gateway.calls.count { it.first == UPDATE_INVENTORY }).isEqualTo(1)
        }
    }

    @Test
    fun differentOperatorOrTargetCannotWriteOrReuseDisplayedData() = runTest {
        for (switch in listOf(true, false)) {
            val gateway = Gateway(first, last)
            val access = Access(gateway)
            val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Inventory(false), this)
            model.show()
            runCurrent()
            val shown = model.content.value as ConsoleContent.Stock
            if (switch) gateway.operatorId = "other" else access.current = target.copy(room = RoomId("!other:test"))
            model.updateInventory(shown, InventoryEdit.CreateSite("Neu"))
            runCurrent()
            assertThat(model.content.value).isEqualTo(ConsoleContent.InventoryUnavailable)
            assertThat(gateway.calls).hasSize(2)
        }
    }
}

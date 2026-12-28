// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "de-w412dp-h880dp")
class InventoryViewTest : RobolectricTest() {
    private val offered = sampleInventory().copy(
        offers = listOf(
            DeviceOffer("one", "TV", "television", "google-tv", "s1"),
            DeviceOffer("two", "TV", "television", "google-tv"),
            DeviceOffer("desk", "Bürolampe", "light", "govee", "s2"),
        ),
    )

    @Test
    fun uncertainRoleOffersOnlyAReadAndHonoursLossOfTheReadMethod() = runAndroidComposeUiTest<ComponentActivity> {
        val link = object : AssistantOperatorSession by PersonalInventoryTest.Gateway() {
            override val channelAccountId = "default"
        }
        val before = MemberRole("member", "main", listOf("operator.read"), ExistingMember("p1", "Example", "review"))
        val after = MemberRole("helper", "main", listOf("operator.read", "operator.questions"))
        val pending = MemberAccessCheck.role(link, before, after)
        val methods = androidx.compose.runtime.mutableStateOf(setOf(MemberInvitation.OPTIONS))
        val checked = mutableListOf<MemberAccessCheck>()
        setContent {
            ElementTheme {
                ManagementRecheck(pending, methods.value) { checked.add(pending) }
            }
        }
        onNodeWithText("Zuordnung erneut prüfen").performClick()
        runOnIdle {
            assertThat(checked).containsExactly(pending)
            methods.value = setOf(MANAGEMENT_ROLE)
        }
        onNodeWithText("Zuordnung erneut prüfen").assertDoesNotExist()
        onNodeWithText("Die Zuordnung konnte nicht geprüft werden.", substring = true).assertIsDisplayed()
    }

    @Test
    fun readerShowsOnlyConfirmedWithdrawalOfAnOpenOffer() = runAndroidComposeUiTest<ComponentActivity> {
        val role = MemberRole("member", "main", listOf("operator.read"), ExistingMember("member", "Example", "review"))
        val choice = OfferChoice(offered.offers.first(), "offer", true)
        val form = OfferSelection(role, listOf(choice))
        setContent {
            ElementTheme {
                Column { OfferSelectionFields(form) }
            }
        }
        onNodeWithText("Diese Person darf derzeit", substring = true).assertIsDisplayed()
        onNodeWithText("Gerät anbieten").assertDoesNotExist()
        onNodeWithText("Angebot zurückziehen").performClick()
        runOnIdle { assertThat(form.select.isCompleted).isFalse() }
        onNode(hasText("Zurückziehen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(form.select.isCompleted).isTrue() }
    }

    @Test
    fun interruptedMemberChangesShowOnlyReadbackForTheAffectedMethods() = runAndroidComposeUiTest<ComponentActivity> {
        val link = object : AssistantOperatorSession by PersonalInventoryTest.Gateway() {
            override val channelAccountId = "default"
        }
        val role = MemberRole("member", "main", listOf("operator.read"), ExistingMember("member", "Sample", "review"))
        val choice = OfferChoice(offered.offers.first(), "offer", true)
        val offer = OfferReadback(OfferSelection(role, listOf(choice)), choice, link)
        val create = SiteChoice(SiteAction.Create, "create")
        val site = SiteReadback(SiteSelection(role, emptyList(), create), create, link)
        val pending = androidx.compose.runtime.mutableStateOf(mapOf(offer.method to offer, site.method to site))
        val seen = mutableListOf<String>()
        val actions = setOf(MANAGEMENT_OFFERS, MANAGEMENT_SITES, MANAGEMENT_NODES)
        setContent {
            ElementTheme {
                Column {
                    MemberDeviceActions(actions, pending.value, edit = { error("Unexpected write path") }) { seen.add(it.method) }
                }
            }
        }
        onNodeWithText("Geräteangebote verwalten").assertDoesNotExist()
        onNodeWithText("Standortrechte verwalten").assertDoesNotExist()
        onNodeWithText("Nodes verwalten").assertIsDisplayed()
        onNodeWithText("Geräteangebot erneut prüfen").performClick()
        runOnIdle { pending.value = pending.value - offer.method }
        onNodeWithText("Geräteangebote verwalten").assertIsDisplayed()
        onNodeWithText("Standortrechte erneut prüfen").performClick()
        runOnIdle {
            assertThat(seen).containsExactly(MANAGEMENT_OFFERS, MANAGEMENT_SITES).inOrder()
            pending.value = emptyMap()
        }
        onNodeWithText("Standortrechte verwalten").assertIsDisplayed()
    }

    @Test
    fun inventoryStartOffersReturnToTheFilteredListAfterCancelling() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { select(LocationFilter("s1")) }
        val stock = offered.copy(devices = List(120) { PersonalDevice("d$it", "Demo $it", "light", "govee", false, "s1") })
        setContent { ElementTheme { InventoryView(stock, nav, false, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Für dich freigegeben · 3").assertIsDisplayed().performClick()
        onNodeWithText("Bürolampe").performScrollTo().performClick()
        onNodeWithText("Abbrechen").performScrollTo().performClick()
        onNodeWithText("Zurück").performClick()
        runOnIdle {
            assertThat(nav.page).isEqualTo(DevicePage.List)
            assertThat(nav.filter).isEqualTo(LocationFilter("s1"))
        }
        onNodeWithText("Demo 0").assertIsDisplayed()
    }

    @Test
    fun inventoryStartAsksOnlyOnTapAndOpensAnOfferWithoutPairing() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false)
        val state = androidx.compose.runtime.mutableStateOf(offered.copy(canManage = false, devices = emptyList()))
        val edits = mutableListOf<InventoryEdit>()
        var requests = 0
        setContent {
            ElementTheme {
                InventoryView(state.value, nav, false, null, {}, {}, { edits.add(it) }, requestAccess = { requests++ })
            }
        }
        onNodeWithText("Für dich freigegeben", substring = true).assertDoesNotExist()
        onNodeWithText("Bürolampe").assertDoesNotExist()
        runOnIdle { assertThat(requests).isEqualTo(0) }
        onNodeWithText("Recht zur Geräteverwaltung anfragen").assertIsDisplayed().performClick()
        runOnIdle {
            assertThat(requests).isEqualTo(1)
            state.value = offered.copy(devices = emptyList())
        }
        onNodeWithText("Recht zur Geräteverwaltung anfragen").assertDoesNotExist()
        onNodeWithText("Für dich freigegeben · 3").performClick()
        onNodeWithText("TV · two").performClick()
        runOnIdle { assertThat(edits).isEmpty() }
        onNodeWithText("Zu meinen Geräten hinzufügen").performScrollTo().performClick()
        runOnIdle {
            assertThat(edits).containsExactly(InventoryEdit.Accept("two"))
            assertThat(nav.page).isEqualTo(DevicePage.List)
        }
    }

    @Test
    @Config(qualifiers = "en-rGB-w360dp-h640dp")
    fun inventoryStartHidesExpiredOffersAndKeepsTheOriginalAddRoute() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false)
        val stock = androidx.compose.runtime.mutableStateOf(offered.copy(devices = emptyList()))
        setContent { ElementTheme { InventoryView(stock.value, nav, false, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Shared with you · 3").assertIsDisplayed().performClick()
        onNodeWithText("TV · one").performScrollTo().performClick()
        runOnIdle { stock.value = stock.value.copy(revision = "changed", canManage = false) }
        onNodeWithText("TV · one").assertDoesNotExist()
        runOnIdle {
            nav.back()
            nav.back()
            assertThat(nav.page).isEqualTo(DevicePage.List)
        }
        onNodeWithText("Shared with you", substring = true).assertDoesNotExist()
        onNodeWithText("You can view the device list.", substring = true).assertIsDisplayed()
        runOnIdle { stock.value = offered.copy(devices = emptyList()) }
        onNodeWithText("Add device").performScrollTo().performClick()
        onNodeWithText("Shared with you").performClick()
        runOnIdle {
            nav.back()
            assertThat(nav.page).isEqualTo(DevicePage.Add)
        }
    }

    @Test
    fun inventoryStartKeepsAnUnresolvedPairingSeparateFromOffers() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { afterSetup() }
        val recheck = InventoryRecheck(InventoryLink.Pending.State.Paired) { error("Unexpected status request") }
        setContent { ElementTheme { InventoryView(offered, nav, true, null, {}, {}, { error("Unexpected update") }, recheck = recheck) } }
        onNodeWithText("Für dich freigegeben · 3").assertDoesNotExist()
        runOnIdle { nav.done() }
        onNodeWithText("Für dich freigegeben · 3").assertIsDisplayed()
        runOnIdle { nav.open(DevicePage.Places) }
        onNodeWithText("Für dich freigegeben · 3").assertDoesNotExist()
    }

    @Test
    fun distinctDeviceSymbolsStayConsistentAcrossOffersAndInventory() = runAndroidComposeUiTest<ComponentActivity> {
        val kinds = listOf(
            "vehicle", "dashcam", "media_receiver", "television", "speaker", "thermostat",
            "ev_charger", "computer", "switch", "light", "other",
        )
        val offers = kinds.map { DeviceOffer(it, "Demo", it, "Demo") }
        val devices = kinds.map { PersonalDevice(it, "Demo", it, "Demo", false) }
        lateinit var offeredIcons: List<ImageVector>
        lateinit var savedIcons: List<ImageVector>
        setContent {
            ElementTheme {
                offeredIcons = offers.map { it.icon() }
                savedIcons = devices.map { it.icon() }
            }
        }
        runOnIdle {
            assertThat(offeredIcons.map { it.root }).containsNoDuplicates()
            assertThat(savedIcons).containsExactlyElementsIn(offeredIcons).inOrder()
        }
    }

    @Test
    fun ownerMustConfirmTheSelectedSiteAndPerson() = runAndroidComposeUiTest<ComponentActivity> {
        val member = ExistingMember("kim-test", "Kim", "review")
        val role = MemberRole("member", "mira", listOf("operator.read", MatrixOperatorConnection.PERSONAL_PAIRING), member)
        val choice = SiteChoice(SiteAction.Grant, "token")
        val site = ReviewedSite("office", "Büro", visible = true, delegated = false, actions = listOf(choice))
        val form = SiteSelection(role, listOf(site), null)
        setContent { ElementTheme { Column { SiteSelectionFields(form) } } }
        onNodeWithText("Raumverwaltung erlauben").performClick()
        onNode(hasText("kim-test") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        onNode(hasText("office") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        runOnIdle { assertThat(form.select.isCompleted).isFalse() }
        onNode(hasText("Raumverwaltung erlauben") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(form.select.isCompleted).isTrue() }
    }

    @Test
    fun emptyInventoryCreationAndFirstLocationAreDifferentConfirmations() = runAndroidComposeUiTest<ComponentActivity> {
        val member = ExistingMember("kim-test", "Kim", "review")
        val role = MemberRole("member", "mira", listOf("operator.read", MatrixOperatorConnection.PERSONAL_PAIRING), member)
        val show = SiteChoice(SiteAction.Show, "first")
        val site = ReviewedSite("office", "Büro", visible = false, delegated = false, actions = listOf(show))
        val form = SiteSelection(role, listOf(site), SiteChoice(SiteAction.Create, "empty"))
        setContent { ElementTheme { Column { SiteSelectionFields(form) } } }
        onNodeWithText("Raumverwaltung erlauben").assertDoesNotExist()
        onNodeWithText("Ohne Standort einrichten").performClick()
        onNodeWithText("leere Geräteliste", substring = true).assertIsDisplayed()
        onNodeWithText("Abbrechen").performClick()
        runOnIdle { assertThat(form.select.isCompleted).isFalse() }
        onNodeWithText("Standort anzeigen").performClick()
        onNodeWithText("Damit wird auch die persönliche Geräteliste eingerichtet.").assertIsDisplayed()
        onNodeWithText("weder Gerätezugriff", substring = true).assertIsDisplayed()
        onNode(hasText("Standort anzeigen") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        runOnIdle {
            assertThat(form.select.isCompleted).isTrue()
            assertThat(form.target(show)).isSameInstanceAs(site)
        }
    }

    @Test
    fun locationDelegateCanEditRoomsButCannotRenameOrUnassignTheSite() = runAndroidComposeUiTest<ComponentActivity> {
        val source = sampleInventory()
        val device = source.devices.first().copy(editable = false, canArrange = true)
        val delegated = source.copy(
            canManage = false,
            sites = source.sites.map { it.copy(editable = false, canArrange = it.id == "s1") },
            devices = listOf(device),
            acceptOnly = true,
        )
        val nav = InventoryNavigation(false).apply { open(DevicePage.Location("s1")) }
        setContent { ElementTheme { InventoryView(delegated, nav, true, null, {}, {}, { error("Unexpected write") }) } }
        onNodeWithText("Du kannst Räume verwalten", substring = true).assertIsDisplayed()
        onNodeWithText("Speichern").assertDoesNotExist()
        onNodeWithText("Entfernen").assertDoesNotExist()
        onNodeWithText("Küche").performClick()
        onNodeWithText("Speichern").assertIsDisplayed()
        runOnIdle { nav.open(DevicePage.Move(device.selection)) }
        onNodeWithText("Standort").performClick()
        onNodeWithText("Ohne Standort").assertDoesNotExist()
        onNodeWithText("Büro").assertDoesNotExist()
        onNode(hasText("Atelier") and hasAnyAncestor(isDialog())).performClick()
        onNodeWithText("Speichern").assertIsNotEnabled()
    }

    @Test
    fun roomWithOneFixedDeviceCannotBeRenamedEvenWhenTheSiteIsEditable() = runAndroidComposeUiTest<ComponentActivity> {
        val editable = sampleInventory()
        val fixed = editable.devices.first().copy(id = "shared", editable = false)
        val mixed = editable.copy(devices = editable.devices + fixed)
        val rename = InventoryEdit.RenameRoom("a", "Salon")
        assertThat(runCatching { mixed.parameters(rename) }.isFailure).isTrue()
        assertThat(editable.parameters(rename)["action"].toString()).isEqualTo("\"room.rename\"")
        val nav = InventoryNavigation(false).apply { open(DevicePage.Room("s1", "a")) }
        setContent { ElementTheme { InventoryView(mixed, nav, true, null, {}, {}, { error("Unexpected write") }) } }
        onNodeWithText("Ein Gerät in diesem Raum", substring = true).assertIsDisplayed()
        onNodeWithText("Speichern").assertDoesNotExist()
        onNodeWithText("Entfernen").assertDoesNotExist()
        runOnIdle { nav.open(DevicePage.Room("s2", "b")) }
        onNodeWithText("Speichern").assertIsDisplayed()
    }

    @Test
    fun offerIdentifiesTheRoomBeforeAcceptanceAndPreventsEditingItsPlacement() = runAndroidComposeUiTest<ComponentActivity> {
        val offer = DeviceOffer("tv", "TV", "television", "google-tv", "s2", roomId = "b")
        val stock = sampleInventory().copy(offers = listOf(offer))
        val nav = InventoryNavigation(false).apply { open(DevicePage.Offers) }
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected write") }) } }
        onNodeWithText("Büro · Küche · Anbieter google-tv").assertIsDisplayed()
        onNodeWithText("TV").performClick()
        onNodeWithText("Büro · Küche · Anbieter google-tv").assertIsDisplayed()
        runOnIdle { nav.open(DevicePage.Room("s2", "b")) }
        onNodeWithText("Entfernen").assertDoesNotExist()
        onNodeWithText("Speichern").assertDoesNotExist()
        onNodeWithText("Geräteangebot", substring = true).assertIsDisplayed()
    }

    @Test
    fun locationAndRoomNamedLikeEmptyOptionsStillSendTheirRealIds() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory().copy(
            sites = listOf(Site("s1", "Ohne Standort", true)),
            rooms = listOf(SiteRoom("a", "s1", "Ohne Raum")),
            devices = listOf(sampleInventory().devices.last()),
        )
        val nav = InventoryNavigation(false).apply { open(DevicePage.Move(sampleInventory().devices.last().selection)) }
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Standort").performClick()
        onNodeWithText("Ohne Standort · s1").performClick()
        onNodeWithText("Ohne Standort · s1").assertIsDisplayed()
        onNodeWithText("Raum").performClick()
        onNodeWithText("Ohne Raum · a").performClick()
        onNodeWithText("Ohne Raum · a").assertIsDisplayed()
        onNodeWithText("Speichern").performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.Move("d3", "s1", "a")) }
    }

    @Test
    @Config(qualifiers = "en-rGB-w412dp-h880dp")
    fun locationFilterSeparatesRealLocationsFromLocalisedChoices() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory().copy(
            sites = listOf(Site("s1", "All locations", true), Site("s2", "No location", true)),
            rooms = listOf(SiteRoom("a", "s1", "No room")),
            devices = listOf(sampleInventory().devices.first()),
        )
        val nav = InventoryNavigation(false).apply { open(DevicePage.Filter) }
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("All locations").assertIsDisplayed()
        onNodeWithText("No location").assertIsDisplayed()
        onNodeWithText("No location · s2").assertIsDisplayed()
        onNodeWithText("All locations · s1").performClick()
        runOnIdle { assertThat(nav.filter).isEqualTo(LocationFilter("s1")) }
        onNodeWithText("Lautsprecher").performClick()
        onNodeWithText("All locations · s1 · No room · a").assertIsDisplayed()
    }

    @Test
    fun legacyNameDoesNotLookLikeRemovalUntilTheUserChoosesIt() = runAndroidComposeUiTest<ComponentActivity> {
        val device = PersonalDevice("d", "TV", "television", "test", true, "s1", room = "Ohne Raum")
        val stock = sampleInventory().copy(devices = listOf(device))
        val nav = InventoryNavigation(false).apply { open(DevicePage.Move(stock.devices.single().selection)) }
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Raum · Ohne Raum").assertIsDisplayed()
        onNodeWithText("Speichern").assertIsNotEnabled()
        onNodeWithText("Raum").performClick()
        onNodeWithText("Ohne Raum").performClick()
        onNodeWithText("Ohne Raum").assertIsDisplayed()
        runOnIdle { assertThat(edits).isEmpty() }
        onNodeWithText("Speichern").performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.Move("d", "s1", null)) }
    }

    @Test
    fun locationDeletionConfirmsTheChosenIdWithoutChangingTheStoredName() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory().copy(
            sites = listOf(Site("s1", "Haus", true), Site("s2", "Haus", true)),
            rooms = emptyList(),
            devices = emptyList(),
        )
        val nav = InventoryNavigation(true)
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Haus · s2").performClick()
        onNodeWithText("Haus").assertIsDisplayed()
        onNodeWithText("Speichern").assertIsNotEnabled()
        onNodeWithText("Entfernen").performClick()
        onNodeWithText("„Haus · s2“ entfernen?", substring = true).assertIsDisplayed()
        runOnIdle { assertThat(edits).isEmpty() }
    }

    @Test
    fun removalDenialKeepsLocationsVisibleAndDistinctFromUnconfirmedChanges() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(true)
        val notice = androidx.compose.runtime.mutableStateOf(InventoryNotice.SiteRemovalDenied)
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, false, notice.value, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Das Gateway hat das Löschen abgelehnt.", substring = true).assertIsDisplayed()
        onNodeWithText("Atelier").assertIsDisplayed()
        onNodeWithText("Änderung nicht bestätigt.", substring = true).assertDoesNotExist()
        runOnIdle { notice.value = InventoryNotice.Unconfirmed }
        onNodeWithText("Änderung nicht bestätigt.", substring = true).assertIsDisplayed()
        onNodeWithText("Das Gateway hat das Löschen abgelehnt.", substring = true).assertDoesNotExist()
        runOnIdle { notice.value = InventoryNotice.ChangeDenied }
        onNodeWithText("Das Gateway hat die Änderung abgelehnt.", substring = true).assertIsDisplayed()
    }

    private suspend fun readSetupOffer(offline: Boolean = false): Pair<PersonalInventory, InventoryMatch> {
        val file = requireNotNull(InventoryViewTest::class.java.getResourceAsStream("/inventory-node-link-synthetic.json"))
        val data = Json.parseToJsonElement(file.bufferedReader().use { it.readText() }) as JsonObject
        val target = OperatorTarget(UserId("@me:test"), RoomId("!dm:test"), UserId("@bot:test"), DeviceId("G"))
        val ref = NodeReference(target, "operator", "a".repeat(64))
        val status = data.getValue("status") as JsonObject
        val reply = if (offline) JsonObject(status + ("connected" to JsonPrimitive(false))) else status
        val session = PersonalInventoryTest.Gateway(data.getValue("inventory").toString(), reply.toString())
        session.methods += NODE_STATUS
        val stock = session.readInventory()
        val link = session.readInventoryLink(ref, stock) as InventoryMatch
        assertThat(link.forStock(stock)).isSameInstanceAs(stock.offers.single())
        assertThat(session.calls.map { it.first }).containsExactly(LIST_INVENTORY, NODE_STATUS).inOrder()
        assertThat(session.calls.last().second).isEqualTo(buildJsonObject {
            put("deviceId", ref.id)
            put("inventoryRevision", stock.revision)
        })
        return stock to link
    }

    @Test
    fun gatewayLinkOpensOnlyTheOfferedDisplayDespiteIdenticalNames() = runAndroidComposeUiTest<ComponentActivity> {
        val (stock, link) = readSetupOffer()
        val nav = InventoryNavigation(false).apply { afterSetup() }
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { edits.add(it) }, link) } }
        onNodeWithText("Bei der Prüfung war das Gerät mit dem Gateway verbunden.").assertIsDisplayed()
        onNodeWithText("Display · second").assertExists()
        onNodeWithText("Display · sample", substring = true).assertIsDisplayed()
        onNodeWithText("Geräteangebot prüfen").performClick()
        onNodeWithText("Display · sample").assertIsDisplayed()
        onNodeWithText("Display · second").assertDoesNotExist()
        onNodeWithText("Zu meinen Geräten hinzufügen").performScrollTo().assertIsDisplayed()
        runOnIdle {
            assertThat(nav.page).isEqualTo(DevicePage.Accept("sample", stock.revision))
            assertThat(edits).isEmpty()
        }
    }

    @Test
    fun offlinePairingShowsOnlyTheLastVerifiedConnectionUntilTheInventoryChanges() = runAndroidComposeUiTest<ComponentActivity> {
        val (stock, link) = readSetupOffer(offline = true)
        val current = androidx.compose.runtime.mutableStateOf(stock, androidx.compose.runtime.referentialEqualityPolicy())
        val nav = InventoryNavigation(false).apply { afterSetup() }
        setContent {
            ElementTheme {
                InventoryView(current.value, nav, true, null, {}, { current.value = stock.copy() }, { error("Unexpected edit") }, link)
            }
        }
        onNodeWithText("Bei der Prüfung war das Gerät gekoppelt und offline.").assertIsDisplayed()
        onNodeWithText("Geräteangebot prüfen").assertIsDisplayed()
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle { assertThat(link.forStock(current.value)).isNull() }
        onNodeWithText("Bei der Prüfung", substring = true).assertDoesNotExist()
        onNodeWithText("Geräteangebot prüfen").assertDoesNotExist()
        onNodeWithText("Zuordnung nicht eindeutig bestätigt.", substring = true).assertIsDisplayed()
    }

    @Test
    fun onlyVisiblePendingHintUsesRefreshForRecheck() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { afterSetup() }
        var retries = 0
        var refreshes = 0
        setContent {
            ElementTheme {
                val retry = InventoryRecheck(InventoryLink.Pending.State.Paired) { retries++ }
                InventoryView(offered, nav, true, null, {}, { refreshes++ }, { error("Unexpected update") }, recheck = retry)
            }
        }
        onNodeWithText("Das Gerät ist gekoppelt.", substring = true).assertIsDisplayed()
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle { assertThat(retries).isEqualTo(1) }
        onNodeWithText("Hinweis schließen").performClick()
        onNodeWithText("Das Gerät ist gekoppelt.", substring = true).assertDoesNotExist()
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle {
            assertThat(retries).isEqualTo(1)
            assertThat(refreshes).isEqualTo(1)
        }
    }

    @Test
    fun profileAssignmentDoesNotSelectAnOfferOrSurviveAnUnverifiedReadback() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { afterSetup() }
        val state = androidx.compose.runtime.mutableStateOf(InventoryLink.Pending.State.Paired)
        setContent {
            ElementTheme {
                val retry = InventoryRecheck(state.value) { state.value = InventoryLink.Pending.State.Unavailable }
                InventoryView(offered, nav, true, null, {}, {}, { error("Unexpected edit") }, recheck = retry)
            }
        }
        val pending = "Die Zuordnung zu deinem Profil steht noch aus."
        val assigned = "Das Gerät ist gekoppelt und deinem Profil zugeordnet."
        onNodeWithText(pending, substring = true).assertIsDisplayed()
        runOnIdle { state.value = InventoryLink.Pending.State.Assigned }
        onNodeWithText(pending, substring = true).assertDoesNotExist()
        onNodeWithText(assigned, substring = true).assertIsDisplayed()
        onNodeWithText("Geräteangebot prüfen").assertDoesNotExist()
        onNodeWithText("Aktualisieren").performClick()
        onNodeWithText(assigned, substring = true).assertDoesNotExist()
        onNodeWithText("Gerätestatus nicht verfügbar.", substring = true).assertIsDisplayed()
        onNodeWithText("Kopplung noch nicht bestätigt.", substring = true).assertDoesNotExist()
    }

    @Test
    fun reviewUsesItsOwnActionOnlyForMissingStatus() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { afterSetup() }
        var taps = 0
        val state = androidx.compose.runtime.mutableStateOf(InventoryLink.Pending.State.Unavailable)
        setContent {
            ElementTheme {
                val retry = InventoryRecheck(state.value, { taps++ }) {}
                InventoryView(offered, nav, true, null, {}, {}, { error("Unexpected edit") }, recheck = retry)
            }
        }
        val action = "Zuordnung erneut prüfen lassen"
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle { assertThat(taps).isEqualTo(0) }
        onNodeWithText(action).performClick()
        runOnIdle {
            assertThat(taps).isEqualTo(1)
            state.value = InventoryLink.Pending.State.Paired
        }
        onNodeWithText(action).assertDoesNotExist()
    }

    @Test
    fun unavailableStatusOffersReadbackWithoutClaimingPairingOrPickingByName() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { afterSetup() }
        var retries = 0
        setContent {
            ElementTheme {
                val retry = InventoryRecheck(InventoryLink.Pending.State.Unavailable) { retries++ }
                InventoryView(offered, nav, true, null, {}, {}, { error("Unexpected edit") }, recheck = retry)
            }
        }
        onNodeWithText("Gerätestatus nicht verfügbar.", substring = true).assertIsDisplayed()
        onNodeWithText("Kopplung noch nicht bestätigt.", substring = true).assertDoesNotExist()
        onNodeWithText("Das Gerät ist gekoppelt.", substring = true).assertDoesNotExist()
        onNodeWithText("Geräteangebot prüfen").assertDoesNotExist()
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle { assertThat(retries).isEqualTo(1) }
        onNodeWithText("Hinweis schließen").performClick()
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle { assertThat(retries).isEqualTo(1) }
    }

    @Test
    fun setupProposesLocationOnlyForTheLinkedDeviceEvenWithIdenticalNames() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory().copy(devices = listOf(
            PersonalDevice("one", "Display", "speaker", "Echo", true),
            PersonalDevice("two", "Display", "speaker", "Echo", true),
        ))
        val nav = InventoryNavigation(false).apply {
            select(LocationFilter("s2"))
            open(DevicePage.Add)
            afterSetup()
        }
        val link = InventoryMatch(stock, stock.devices.last(), connected = true)
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { edits.add(it) }, link) } }

        onNodeWithText("Display · one").performClick()
        onNodeWithText("Standort und Raum").performClick()
        onNodeWithText("Ohne Standort").assertIsDisplayed()
        onNodeWithText("Speichern").assertIsNotEnabled()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Gerätedetails öffnen").performClick()
        onNodeWithText("Standort und Raum").performClick()
        onNodeWithText("Büro").assertIsDisplayed()
        onNodeWithText("Nach dem Speichern", substring = true).assertIsDisplayed()
        runOnIdle { assertThat(edits).isEmpty() }
        onNodeWithText("Speichern").performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.Move("two", "s2", null)) }
    }

    @Test
    fun pendingSetupStillAllowsAnExplicitLocationWithoutPrefillingAnotherDevice() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory()
        val nav = InventoryNavigation(false).apply {
            select(LocationFilter("s2"))
            open(DevicePage.Add)
            afterSetup()
            open(DevicePage.Move(sampleInventory().devices.last().selection))
        }
        val edits = mutableListOf<InventoryEdit>()
        val pending = InventoryRecheck(InventoryLink.Pending.State.Unavailable) { error("Unexpected status check") }
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { edits.add(it) }, recheck = pending) } }
        onNodeWithText("Ohne Standort").assertIsDisplayed()
        onNodeWithText("Speichern").assertIsNotEnabled()
        onNodeWithText("Standort").performClick()
        onNodeWithText("Atelier").performClick()
        onNodeWithText("Speichern").performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.Move("d3", "s1", null)) }
    }

    @Test
    fun losingTheExactMatchClearsTheSuggestedSiteAndRoomWhileEditing() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory()
        val nav = InventoryNavigation(false).apply {
            select(LocationFilter("s2"))
            open(DevicePage.Add)
            afterSetup()
            open(DevicePage.Move(sampleInventory().devices.last().selection))
        }
        val link = androidx.compose.runtime.mutableStateOf(InventoryMatch(stock, stock.devices.last(), connected = true))
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected update") }, link.value) } }
        onNodeWithText("Büro").assertIsDisplayed()
        onNodeWithText("Raum").performClick()
        onNodeWithText("Küche").performClick()
        onNodeWithText("Küche").assertIsDisplayed()
        runOnIdle { link.value = InventoryMatch(stock.copy(), stock.devices.last(), connected = true) }
        onNodeWithText("Ohne Standort").assertIsDisplayed()
        onNodeWithText("Küche").assertDoesNotExist()
        onNodeWithText("Speichern").assertIsNotEnabled()
    }

    @Test
    fun setupMatchOpensDeviceDetailsAndNeverMovesTheDevice() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory()
        val nav = InventoryNavigation(false).apply {
            select(LocationFilter("s2"))
            open(DevicePage.Add)
            afterSetup()
        }
        val link = InventoryMatch(stock, stock.devices.first(), connected = true)
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected update") }, link) } }
        onNodeWithText("Gerätedetails öffnen").assertIsDisplayed().performClick()
        runOnIdle { assertThat(nav.page).isEqualTo(DevicePage.Detail(sampleInventory().devices.first().selection)) }
        onNodeWithText("Atelier · Küche").assertIsDisplayed()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Hinweis schließen").performClick()
        onNodeWithText("Gerätedetails öffnen").assertDoesNotExist()
    }

    @Test
    fun setupOfferRequiresSeparateConfirmationAndBackReturnsToTheList() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { afterSetup() }
        val link = InventoryMatch(offered, offered.offers[1], connected = true)
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(offered, nav, true, null, {}, {}, { edits.add(it) }, link) } }
        onNodeWithText("Geräteangebot prüfen").performClick()
        onNodeWithText("TV · two").assertIsDisplayed()
        onNodeWithText("Abbrechen").performScrollTo().performClick()
        onNodeWithText("Geräteangebot prüfen").performClick()
        runOnIdle { assertThat(edits).isEmpty() }
        onNodeWithText("Zu meinen Geräten hinzufügen").performScrollTo().performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.Accept("two")) }
    }

    @Test
    fun setupConfirmationExpiresWhenTheLinkBelongsToAnotherRead() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { afterSetup() }
        val link = androidx.compose.runtime.mutableStateOf(InventoryMatch(offered, offered.offers[1], connected = true))
        setContent { ElementTheme { InventoryView(offered, nav, true, null, {}, {}, { error("Unexpected update") }, link.value) } }
        onNodeWithText("Geräteangebot prüfen").performClick()
        onNodeWithText("Zu meinen Geräten hinzufügen").assertExists()
        runOnIdle { link.value = InventoryMatch(offered.copy(), offered.offers[1], connected = true) }
        onNodeWithText("Zu meinen Geräten hinzufügen").assertDoesNotExist()
        runOnIdle { link.value = InventoryMatch(offered, offered.offers[0], connected = true) }
        onNodeWithText("Zu meinen Geräten hinzufügen").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        runOnIdle { assertThat(nav.page).isEqualTo(DevicePage.List) }
    }

    @Test
    fun acceptedOfferOpensTheExactDeviceAtItsReportedLocation() = checkOfferResult(null)

    @Test
    fun unconfirmedOfferStillShowsTheActualDeviceWithoutRepeatingTheEdit() = checkOfferResult(InventoryNotice.Unconfirmed)

    @Test
    fun deniedOfferNeverOpensDetailsEvenWhenAnotherClientAcceptedIt() = checkOfferResult(InventoryNotice.ChangeDenied)

    @Test
    fun missingOfferResultDoesNotSelectANamesake() = checkOfferResult(null, id = "other")

    @Test
    fun changedProviderDoesNotOpenAReplacementWithTheSameId() = checkOfferResult(null, provider = "replacement")

    @Test
    fun offerWithoutLocationFollowsOnlyTheFirstReadAndRespectsManualNavigation() {
        val nav = InventoryNavigation(false)
        val offer = offered.offers[1]
        val device = PersonalDevice(offer.id, offer.name, offer.kind, offer.provider, true)
        val stock = offered.copy(devices = listOf(device), offers = emptyList())
        nav.afterEdit(offer)
        nav.reconcile(stock)
        assertThat(nav.page).isEqualTo(DevicePage.Detail(offer.selection))
        assertThat(nav.filter).isEqualTo(LocationFilter(null))

        nav.afterEdit(offer)
        nav.reconcile(stock.copy(sites = emptyList(), rooms = emptyList()))
        assertThat(nav.page).isEqualTo(DevicePage.Detail(offer.selection))
        assertThat(nav.filter).isNull()

        nav.afterEdit(offer)
        nav.select(LocationFilter("s1"))
        nav.reconcile(stock)
        assertThat(nav.page).isEqualTo(DevicePage.List)
        assertThat(nav.filter).isEqualTo(LocationFilter("s1"))

        nav.afterEdit(offer)
        nav.open(DevicePage.Add)
        nav.reconcile(stock)
        assertThat(nav.page).isEqualTo(DevicePage.Add)
    }

    private fun checkOfferResult(
        notice: InventoryNotice?,
        id: String = "two",
        provider: String = "google-tv",
    ) = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { select(LocationFilter("s1")) }
        val actual = PersonalDevice(id, "TV", "television", provider, true, "s2", "b")
        val fleet = List(120) { actual.copy(id = "tv-$it") }
        val stock = androidx.compose.runtime.mutableStateOf(offered)
        val message = androidx.compose.runtime.mutableStateOf<InventoryNotice?>(null)
        val edits = mutableListOf<InventoryEdit>()
        setContent {
            ElementTheme {
                InventoryView(stock.value, nav, false, message.value, {}, {}, {
                    edits.add(it)
                    message.value = notice
                    stock.value = offered.copy(revision = "revision-B", devices = fleet + actual, offers = emptyList())
                })
            }
        }
        onNodeWithText("Für dich freigegeben · 3").performClick()
        onNodeWithText("TV · two").performClick()
        onNodeWithText("Zu meinen Geräten hinzufügen").performScrollTo().performClick()
        if (notice == InventoryNotice.Unconfirmed) onNodeWithText("Änderung nicht bestätigt.", substring = true).assertIsDisplayed()
        if (notice == InventoryNotice.ChangeDenied) onNodeWithText("Das Gateway hat die Änderung abgelehnt.", substring = true).assertIsDisplayed()
        if (notice != InventoryNotice.ChangeDenied && id == "two" && provider == "google-tv") {
            runOnIdle {
                assertThat(nav.page).isEqualTo(DevicePage.Detail(offered.offers[1].selection))
                assertThat(nav.filter).isEqualTo(LocationFilter("s2"))
            }
            onNodeWithText("TV · two").assertIsDisplayed()
            onNodeWithText("Büro · Küche").assertIsDisplayed()
            onNodeWithText("Zurück").performClick()
        }
        runOnIdle {
            assertThat(nav.page).isEqualTo(DevicePage.List)
            stock.value = stock.value.copy(revision = "revision-C", devices = listOf(actual.copy(id = "two", provider = "google-tv")))
        }
        runOnIdle {
            assertThat(nav.page).isEqualTo(DevicePage.List)
            assertThat(edits).containsExactly(InventoryEdit.Accept("two"))
        }
    }

    @Test
    @Config(qualifiers = "en-rGB-w412dp-h880dp")
    fun previousSetupMatchCannotReplaceManualChoiceOnAnotherRevision() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { afterSetup() }
        val stock = offered.copy(revision = "later")
        val link = InventoryMatch(offered, offered.offers.first(), connected = true)
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected update") }, link) } }
        onNodeWithText("Review device offer").assertDoesNotExist()
        onNodeWithText("Device match unconfirmed.", substring = true).assertIsDisplayed()
        onNodeWithText("at the last check", substring = true).assertDoesNotExist()
        onNodeWithText("Lautsprecher").performClick()
        runOnIdle { assertThat(nav.page).isEqualTo(DevicePage.Detail(sampleInventory().devices.first().selection)) }
    }

    @Test
    fun gatewayProjectionKeepsGrantsBoundToTheScreenBeingViewed() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false)
        val stock = PersonalInventoryTest.grantsProjection()
        setContent { ElementTheme { InventoryView(stock, nav, false, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Fernseher im Ferienhaus").performClick()
        onNodeWithText("Der Zugriff ruht.", substring = true).assertIsDisplayed()
        onNodeWithText("Lesen · Steuern · Beobachten · Führen").assertIsDisplayed()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Leselampe").performClick()
        onNodeWithText("Zuordnung änderbar").assertIsDisplayed()
        onNodeWithText("Lesen").assertIsDisplayed()
        onNodeWithText("Steuern", substring = true).assertDoesNotExist()
        onNodeWithText("Der Zugriff ruht.", substring = true).assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Gerät hinzufügen").performScrollTo().performClick()
        onNodeWithText("Für dich freigegeben").performClick()
        onNodeWithText("Fernseher").performClick()
        onNodeWithText("Lesen · Steuern").assertIsDisplayed()
        onNodeWithText("Zu meinen Geräten hinzufügen").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun reportedPausePrecedesConfiguredAgentPermissionsOnAReadOnlyDevice() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Detail(sampleInventory().devices.first().selection)) }
        val device = sampleInventory().devices.first().copy(
            placementPending = true, agentGrants = setOf(AgentGrant.Guide, AgentGrant.Observe, AgentGrant.Control, AgentGrant.Read),
        )
        val stock = sampleInventory(false).copy(devices = listOf(device))
        setContent { ElementTheme { InventoryView(stock, nav, false, null, {}, {}, { error("Unexpected update") }) } }
        val pause = onNodeWithText("Der Zugriff ruht.", substring = true).fetchSemanticsNode()
        onNodeWithText("Deine Geräteverwaltung").assertIsDisplayed()
        onNodeWithText("Nur ansehen").assertIsDisplayed()
        onNodeWithText("Standort und Raum").assertDoesNotExist()
        onNodeWithText("Freigaben für deinen Agenten").assertIsDisplayed()
        val grants = onNodeWithText("Lesen · Steuern · Beobachten · Führen").assertIsDisplayed().fetchSemanticsNode()
        assertThat(pause.boundsInRoot.bottom).isAtMost(grants.boundsInRoot.top)
        onNodeWithText("Für dieses Profil eingerichtet.", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun statusPathFollowsRefreshAndDisappearsWhenPausedOrUnconfirmed() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Detail(sampleInventory().devices.first().selection)) }
        val device = sampleInventory().devices.first().copy(agentGrants = setOf(AgentGrant.Read), statusPath = StatusPath.Stationary)
        val current = androidx.compose.runtime.mutableStateOf(device)
        setContent {
            ElementTheme {
                InventoryView(sampleInventory().copy(devices = listOf(current.value)), nav, false, null, {}, {}, { error("Unexpected update") })
            }
        }
        onNodeWithText("Stationäre Node verbunden. Das Gerät selbst wurde nicht abgefragt.").performScrollTo().assertIsDisplayed()
        runOnIdle { current.value = device.copy(statusPath = StatusPath.Mobile) }
        onNodeWithText("Mobile Node verbunden.", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Stationäre Node verbunden.", substring = true).assertDoesNotExist()
        runOnIdle { current.value = device.copy(statusPath = StatusPath.Unavailable) }
        onNodeWithText("Keine passende Node verfügbar.", substring = true).performScrollTo().assertIsDisplayed()
        for (hidden in listOf(device.copy(statusPath = null), device.copy(placementPending = true), device.copy(agentGrants = emptySet()))) {
            runOnIdle { current.value = hidden }
            onNodeWithText("Statuszugang beim letzten Abruf").assertDoesNotExist()
        }
    }

    @Test
    fun refreshingFromReadToUnknownToNoneDoesNotRetainOldAgentPermissions() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Detail(sampleInventory().devices.first().selection)) }
        val device = sampleInventory().devices.first()
        val current = androidx.compose.runtime.mutableStateOf(device.copy(agentGrants = setOf(AgentGrant.Read)))
        setContent {
            ElementTheme {
                InventoryView(sampleInventory().copy(devices = listOf(current.value)), nav, false, null, {}, {}, { error("Unexpected update") })
            }
        }
        onNodeWithText("Lesen").assertIsDisplayed()
        runOnIdle { current.value = device }
        onNodeWithText("Keine verlässlichen Angaben.").assertIsDisplayed()
        onNodeWithText("Lesen").assertDoesNotExist()
        runOnIdle { current.value = device.copy(agentGrants = emptySet()) }
        onNodeWithText("Für dieses Gerät sind keine Freigaben eingerichtet.").assertIsDisplayed()
        onNodeWithText("Keine verlässlichen Angaben.").assertDoesNotExist()
        onNodeWithText("Zuordnung änderbar").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rGB-w412dp-h880dp")
    fun offerShowsOnlyItsOwnAgentGrantsBeforeConfirmation() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Offers) }
        val edits = mutableListOf<InventoryEdit>()
        val stock = offered.copy(offers = listOf(
            offered.offers[0].copy(agentGrants = setOf(AgentGrant.Read, AgentGrant.Control)),
            offered.offers[1].copy(agentGrants = setOf(AgentGrant.Observe, AgentGrant.Guide)),
        ))
        setContent { ElementTheme { InventoryView(stock, nav, false, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("TV · one").performClick()
        onNodeWithText("Permissions for your agent").assertIsDisplayed()
        onNodeWithText("Read · Control").assertIsDisplayed()
        onNodeWithText("Cancel").performScrollTo().performClick()
        onNodeWithText("TV · two").performClick()
        onNodeWithText("Read · Control").assertDoesNotExist()
        onNodeWithText("Observe · Guide").assertIsDisplayed()
        onNodeWithText("Configured for this profile.", substring = true).assertIsDisplayed()
        runOnIdle { assertThat(edits).isEmpty() }
        onNodeWithText("Add to my devices").performScrollTo().performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.Accept("two")) }
    }

    @Test
    fun choosingAnOfferRequiresConfirmationAndIgnoresTheSetupLocation() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { select(LocationFilter("s1")) }
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(offered, nav, true, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Gerät hinzufügen").performScrollTo().performClick()
        onNodeWithText("Gerät koppeln").assertExists()
        onNodeWithText("Für dich freigegeben").performClick()
        onNodeWithText("TV und Medien").assertIsDisplayed()
        onNodeWithText("Licht").assertExists()
        onNodeWithText("Atelier · Anbieter google-tv").assertIsDisplayed()
        onNodeWithText("Ohne Standort · Anbieter google-tv").assertIsDisplayed()
        onNodeWithText("TV · one").performClick()
        onNodeWithText("Abbrechen").performScrollTo().performClick()
        onNodeWithText("TV · two").performClick()
        onNodeWithText("Ohne Standort · Anbieter google-tv").assertIsDisplayed()
        runOnIdle { assertThat(edits).isEmpty() }
        onNodeWithText("Zu meinen Geräten hinzufügen").performScrollTo().performClick()
        runOnIdle {
            assertThat(edits).containsExactly(InventoryEdit.Accept("two"))
            assertThat(nav.page).isEqualTo(DevicePage.List)
            assertThat(nav.filter).isNull()
            assertThat(nav.proposal).isNull()
        }
    }

    @Test
    fun onlySharedKindsExtendTheSetupMenuAndAnUnknownKindNeverEnablesPairing() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Add) }
        val state = androidx.compose.runtime.mutableStateOf(offered.copy(offers = listOf(
            DeviceOffer("new", "Sensor A", "weather_sensor", "example"),
            DeviceOffer("new2", "Sensor B", "weather_sensor", "example"),
            DeviceOffer("pc", "PC A", "computer", "windows-remote"),
            DeviceOffer("sw", "Switch A", "switch", "fritz"),
        )))
        setContent { ElementTheme { InventoryView(state.value, nav, true, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Licht").assertDoesNotExist()
        onNodeWithText("Schalter").performScrollTo().performClick()
        onNodeWithText("Switch A").assertIsDisplayed()
        onNodeWithText("Sensor A").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Computer").performScrollTo().performClick()
        onNodeWithText("PC A").assertIsDisplayed()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Für dich freigegeben · 2").performScrollTo().assertIsDisplayed()
        onNodeWithText("Weitere Geräte").performClick()
        onNodeWithText("Sensor A").assertIsDisplayed()
        onNodeWithText("Sensor B").assertIsDisplayed()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        runOnIdle { state.value = state.value.copy(canManage = false) }
        onNodeWithText("Sensor A").assertDoesNotExist()
        onNodeWithText("Sensor B").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Weitere Geräte").assertDoesNotExist()
        onNodeWithText("Für dich freigegeben · 2").assertDoesNotExist()
    }

    @Test
    fun categoryOffersUseOnlyMatchingDevicesAndKeepTheSelectedLocationSeparate() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply {
            select(LocationFilter("s1"))
            open(DevicePage.Add)
        }
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(offered, nav, false, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Licht").performScrollTo().performClick()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        onNodeWithText("TV · one").assertDoesNotExist()
        onNodeWithText("Bürolampe").performClick()
        onNodeWithText("Büro · Anbieter govee").assertIsDisplayed()
        onNodeWithText("Abbrechen").performScrollTo().performClick()
        onNodeWithText("Licht").assertIsDisplayed()
        runOnIdle {
            assertThat(nav.proposal).isEqualTo(LocationFilter("s1"))
            assertThat(edits).isEmpty()
        }
        onNodeWithText("Bürolampe").performClick()
        onNodeWithText("Zu meinen Geräten hinzufügen").performScrollTo().performClick()
        runOnIdle {
            assertThat(nav.filter).isNull()
            assertThat(nav.proposal).isNull()
            assertThat(edits).containsExactly(InventoryEdit.Accept("desk"))
        }
    }

    @Test
    fun mediaGuideSeparatesLocalSearchFromAlreadyConfiguredDevices() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Add) }
        val state = androidx.compose.runtime.mutableStateOf(offered)
        setContent { ElementTheme { InventoryView(state.value, nav, true, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("TV und Medien").performScrollTo().performClick()
        onNodeWithText("Google TV").assertIsDisplayed()
        onNodeWithText("Im WLAN suchen").assertDoesNotExist()
        onNodeWithText("Bürolampe").assertDoesNotExist()
        onNodeWithText("TV · one").performClick()
        onNodeWithText("Zu meinen Geräten hinzufügen").assertExists()
        runOnIdle { state.value = offered.copy(revision = "B") }
        onNodeWithText("Zu meinen Geräten hinzufügen").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        runOnIdle { assertThat(nav.page).isEqualTo(DevicePage.Guide(DeviceGroup.Media)) }
        onNodeWithText("TV · two").assertExists()
        runOnIdle { state.value = offered.copy(canManage = false) }
        onNodeWithText("TV · two").assertDoesNotExist()
        onNodeWithText("Für dich freigegeben").assertDoesNotExist()
        onNodeWithText("Google TV").assertExists()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Licht").assertDoesNotExist()
    }

    @Test
    fun chargerOfferDoesNotEnableNodeSetupOrImplicitAcceptance() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Add) }
        val state = androidx.compose.runtime.mutableStateOf(offered.copy(offers = listOf(DeviceOffer("ev", "Garage", "ev_charger", "goe"))))
        setContent { ElementTheme { InventoryView(state.value, nav, true, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Laden").performScrollTo().performClick()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        onNodeWithText("Zu meinen Geräten hinzufügen").assertDoesNotExist()
        onNodeWithText("Garage").assertIsDisplayed()
        runOnIdle { state.value = offered }
        onNodeWithText("Garage").assertDoesNotExist()
        onNodeWithText("Für dich freigegeben").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rGB-w412dp-h880dp")
    fun vehicleOfferDoesNotBecomeACommaPairing() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Guide(DeviceGroup.Vehicle)) }
        val stock = offered.copy(offers = listOf(
            DeviceOffer("v", "Demo", "vehicle", "smartcar"),
            DeviceOffer("c", "Demo", "dashcam", "comma-sensors"),
        ))
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Comma 4").assertIsDisplayed()
        onNodeWithText("Demo · v").performScrollTo().performClick()
        onNodeWithText("No location · Provider smartcar").assertIsDisplayed()
        onNodeWithText("Cancel").performScrollTo().performClick()
        onNodeWithText("Demo · c").performScrollTo().performClick()
        onNodeWithText("No location · Provider comma-sensors").assertIsDisplayed()
        runOnIdle { assertThat(nav.page).isInstanceOf(DevicePage.Accept::class.java) }
    }

    @Test
    fun offersAreIndependentOfNodeSetupAndStaleConfirmationIsRemoved() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Add) }
        val state = androidx.compose.runtime.mutableStateOf(offered)
        setContent { ElementTheme { InventoryView(state.value, nav, false, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        onNodeWithText("Für dich freigegeben").performClick()
        onNodeWithText("TV · one").performClick()
        onNodeWithText("Zu meinen Geräten hinzufügen").assertExists()
        runOnIdle { state.value = offered.copy(revision = "B") }
        onNodeWithText("Zu meinen Geräten hinzufügen").assertDoesNotExist()
        runOnIdle {
            state.value = offered.copy(canManage = false)
            nav.open(DevicePage.Add)
        }
        onNodeWithText("Für dich freigegeben").assertDoesNotExist()
        runOnIdle { state.value = sampleInventory() }
        onNodeWithText("Für dich freigegeben").assertDoesNotExist()
    }

    @Test
    fun locationFilterReturnsFromSharedEditorWithSelection() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false)
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Alle Standorte").performClick()
        onNodeWithText("Atelier").performClick()
        onNodeWithText("Lautsprecher").assertIsDisplayed()
        onAllNodesWithText("Lampe").assertCountEquals(0)
        onAllNodesWithText("Atelier")[0].performClick()
        onNodeWithText("Standorte verwalten").performScrollTo().performClick()
        onNodeWithText("Atelier").performClick()
        onNodeWithText("Küche").performScrollTo().performClick()
        onNodeWithText("Küche").performTextReplacement("Kochbereich")
        onNodeWithText("Speichern").performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.RenameRoom("a", "Kochbereich")) }
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Meine Geräte").assertExists()
        runOnIdle { assertThat(nav.filter).isEqualTo(LocationFilter("s1")) }
    }

    @Test
    fun reportedPauseIsShownOnOneDeviceAndInItsAssignmentUntilRefreshed() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false)
        val stock = sampleInventory()
        val current = androidx.compose.runtime.mutableStateOf(stock.copy(devices = stock.devices.map { it.copy(placementPending = it.id == "d1") }))
        setContent { ElementTheme { InventoryView(current.value, nav, true, null, {}, {}, { error("Unexpected update") }) } }
        onAllNodesWithText("Zugriff pausiert").assertCountEquals(1)
        onNodeWithText("Zugriff pausiert").performClick()
        onNodeWithText("Lautsprecher").assertIsDisplayed()
        onNodeWithText("Der Zugriff ruht.", substring = true).assertIsDisplayed()
        onNodeWithText("Standort und Raum").performClick()
        onNodeWithText("Der Zugriff ruht.", substring = true).assertIsDisplayed()
        onNodeWithText("Raum").performClick()
        onNodeWithText("Ohne Raum").performClick()
        onNodeWithText("Nach dem Speichern", substring = true).assertDoesNotExist()
        onNodeWithText("Der Zugriff ruht.", substring = true).assertIsDisplayed()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Zurück").performClick()
        runOnIdle { current.value = stock }
        onNodeWithText("Zugriff pausiert").assertDoesNotExist()
    }

    @Test
    fun roomOnlyAndRevertedLocationNeverWarnOfANewPause() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Move(sampleInventory().devices.first().selection)) }
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Nach dem Speichern", substring = true).assertDoesNotExist()
        onNodeWithText("Standort").performClick()
        onNodeWithText("Büro").performClick()
        onNodeWithText("Nach dem Speichern", substring = true).assertIsDisplayed()
        onNodeWithText("Standort").performClick()
        onNodeWithText("Atelier").performClick()
        onNodeWithText("Nach dem Speichern", substring = true).assertDoesNotExist()
        onNodeWithText("Der Zugriff ruht.", substring = true).assertDoesNotExist()
        onNodeWithText("Speichern").performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.Move("d1", "s1", null)) }
    }

    @Test
    @Config(qualifiers = "en-rGB-w412dp-h880dp")
    fun assigningFromNoLocationWarnsBeforeSavingInEnglish() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Move(sampleInventory().devices.last().selection)) }
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("After saving", substring = true).assertDoesNotExist()
        onNodeWithText("Location").performClick()
        onNodeWithText("Atelier").performClick()
        onNodeWithText("After saving, access will be paused", substring = true).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rGB-w412dp-h880dp")
    fun readOnlyDevicesShowThePauseWithoutAnEditAction() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false)
        val device = sampleInventory().devices.first().copy(placementPending = true)
        val stock = sampleInventory(false).copy(devices = listOf(device))
        setContent { ElementTheme { InventoryView(stock, nav, false, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Access paused").performClick()
        onNodeWithText("Access is paused.", substring = true).assertIsDisplayed()
        onNodeWithText("Location and room").assertDoesNotExist()
    }

    @Test
    fun refusedMoveKeepsTheDeviceAtItsActualSite() = checkMoveReadback(InventoryNotice.ChangeDenied, "s1")

    @Test
    fun unconfirmedMoveFollowsTheUnassignedDeviceFromReadback() = checkMoveReadback(InventoryNotice.Unconfirmed, null)

    @Test
    fun confirmedMoveShowsThePausedDeviceAtItsNewSite() = checkMoveReadback(null, "s2")

    @Test
    fun missingDeviceAfterMoveDoesNotSelectANamesake() = checkMoveReadback(InventoryNotice.Unconfirmed, "s2", removed = true)

    private fun checkMoveReadback(notice: InventoryNotice?, site: String?, removed: Boolean = false) = runAndroidComposeUiTest<ComponentActivity> {
        val original = sampleInventory()
        val device = original.devices.first()
        val nav = InventoryNavigation(false).apply {
            select(LocationFilter("s1"))
            open(DevicePage.Move(device.selection))
        }
        val stock = androidx.compose.runtime.mutableStateOf(original)
        val message = androidx.compose.runtime.mutableStateOf<InventoryNotice?>(null)
        val edits = mutableListOf<InventoryEdit>()
        setContent {
            ElementTheme {
                InventoryView(stock.value, nav, true, message.value, {}, {}, {
                    edits.add(it)
                    message.value = notice
                    if (notice != InventoryNotice.ChangeDenied) {
                        val actual = device.copy(siteId = site, roomId = null, placementPending = true)
                        val returned = if (removed) actual.copy(id = "another") else actual
                        stock.value = original.copy(revision = "revision-B", devices = listOf(returned))
                    }
                })
            }
        }
        onNodeWithText("Standort").performClick()
        onNodeWithText("Büro").performClick()
        onNodeWithText("Speichern").performClick()
        runOnIdle {
            assertThat(edits).containsExactly(InventoryEdit.Move(device.id, "s2", null))
            assertThat(nav.filter).isEqualTo(if (removed) null else LocationFilter(site))
        }
        onNodeWithText(device.name).assertIsDisplayed()
        when (notice) {
            InventoryNotice.ChangeDenied -> onNodeWithText("Das Gateway hat die Änderung abgelehnt.", substring = true).assertIsDisplayed()
            InventoryNotice.Unconfirmed -> onNodeWithText("Änderung nicht bestätigt.", substring = true).assertIsDisplayed()
            else -> onNodeWithText("Zugriff pausiert").assertIsDisplayed()
        }
        runOnIdle {
            nav.select(LocationFilter("s1"))
            stock.value = stock.value.copy(revision = "revision-C")
        }
        runOnIdle { assertThat(nav.filter).isEqualTo(LocationFilter("s1")) }
    }

    @Test
    fun removingTheLocationNeedsExplicitSave() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false)
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Lautsprecher").performClick()
        onNodeWithText("Standort und Raum").performClick()
        onNodeWithText("Standort").performClick()
        onNodeWithText("Ohne Standort").performClick()
        onNodeWithText("Nach dem Speichern ruht der Zugriff", substring = true).assertIsDisplayed()
        onAllNodesWithText("Küche").assertCountEquals(0)
        runOnIdle { assertThat(edits).isEmpty() }
        onNodeWithText("Speichern").performScrollTo().performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.Move("d1", null, null)) }
    }

    @Test
    fun accessRequestIsExplicitAndOffersAppearOnlyAfterRefresh() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Add) }
        val state = androidx.compose.runtime.mutableStateOf(sampleInventory(false))
        var requests = 0
        setContent {
            ElementTheme {
                InventoryView(state.value, nav, false, null, {}, {}, { error("Unexpected update") }, requestAccess = { requests++ })
            }
        }
        onNodeWithText("Um freigegebene Geräte zu sehen", substring = true).assertIsDisplayed()
        onNodeWithText("Für dich freigegeben").assertDoesNotExist()
        runOnIdle { assertThat(requests).isEqualTo(0) }
        onNodeWithText("Recht zur Geräteverwaltung anfragen").performClick()
        runOnIdle {
            assertThat(requests).isEqualTo(1)
            state.value = offered
        }
        onNodeWithText("Recht zur Geräteverwaltung anfragen").assertDoesNotExist()
        onNodeWithText("Für dich freigegeben").performClick()
        onNodeWithText("Bürolampe").assertExists()
    }

    @Test
    fun personalRequestIsVisibleWithAnExistingDeviceAndDoesNotGrantOfferAccess() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory(false).copy(sites = emptyList(), rooms = emptyList(), devices = sampleInventory().devices.takeLast(1))
        val nav = InventoryNavigation(false)
        val pairing = androidx.compose.runtime.mutableStateOf(false)
        val available = androidx.compose.runtime.mutableStateOf(true)
        var requests = 0
        val label = "Zugriff auf zugewiesene Geräte anfragen"
        setContent {
            ElementTheme {
                InventoryView(
                    stock, nav, pairing.value, null, {}, {}, { error("Unexpected update") },
                    requestAccess = if (available.value) ({ requests++ }) else null,
                    personalOnly = available.value,
                )
            }
        }
        onNodeWithText("Steckdose").assertIsDisplayed()
        onNodeWithText("Recht zur Geräteverwaltung anfragen").assertDoesNotExist()
        onNodeWithText(label).assertIsDisplayed()
        runOnIdle {
            assertThat(requests).isEqualTo(0)
            nav.afterSetup()
        }
        onNodeWithText(label).assertDoesNotExist()
        runOnIdle { nav.done() }
        onNodeWithText(label).performClick()
        runOnIdle {
            assertThat(requests).isEqualTo(1)
            assertThat(nav.page).isEqualTo(DevicePage.List)
            available.value = false
        }
        onNodeWithText(label).assertDoesNotExist()
        onNodeWithText("Gerät hinzufügen").assertDoesNotExist()
        runOnIdle { pairing.value = true }
        onNodeWithText("Gerät hinzufügen").performScrollTo().performClick()
        onNodeWithText("Du kannst neue Geräte koppeln.", substring = true).assertIsDisplayed()
        onNodeWithText("Gerät koppeln").assertIsDisplayed()
        onNodeWithText("Für dich freigegeben", substring = true).assertDoesNotExist()
        onNodeWithText(label).assertDoesNotExist()
        runOnIdle { pairing.value = false }
        onNodeWithText("Du kannst die Geräteliste ansehen.", substring = true).assertIsDisplayed()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        runOnIdle { assertThat(requests).isEqualTo(1) }
    }

    @Test
    fun fullAccessWithEmptyOffersDoesNotSuggestAnotherRequest() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Add) }
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, null, {}, {}, {}) } }
        onNodeWithText("Es gibt keine weiteren Geräte zum Übernehmen.").assertIsDisplayed()
        onNodeWithText("Recht zur Geräteverwaltung anfragen").assertDoesNotExist()
        onNodeWithText("Gerät koppeln").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rGB-w360dp-h640dp")
    fun pairingRightChangesTheActionEvenWithoutInventoryManagement() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory(false).copy(sites = emptyList(), rooms = emptyList(), devices = emptyList())
        val nav = InventoryNavigation(false)
        val pairing = androidx.compose.runtime.mutableStateOf(false)
        setContent { ElementTheme { InventoryView(stock, nav, pairing.value, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Add device").assertDoesNotExist()
        onNodeWithText("View device types").performScrollTo().performClick()
        onNodeWithText("View device types").assertIsDisplayed()
        runOnIdle { pairing.value = true }
        onNodeWithText("Add device").assertIsDisplayed()
        onNodeWithText("You can pair new devices.", substring = true).assertIsDisplayed()
        onNodeWithText("You can view the device list.", substring = true).assertDoesNotExist()
        onNodeWithText("View device types").assertDoesNotExist()
        runOnIdle { pairing.value = false }
        onNodeWithText("View device types").assertIsDisplayed()
        onNodeWithText("Add device").assertDoesNotExist()
    }

    @Test
    fun noSitesNoRightsAndUnsupportedSetup() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory(false).copy(sites = emptyList(), rooms = emptyList(), devices = sampleInventory().devices.takeLast(1))
        val nav = InventoryNavigation(false)
        setContent { ElementTheme { InventoryView(stock, nav, false, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Steckdose").assertIsDisplayed()
        onNodeWithText("Standort anlegen").assertDoesNotExist()
        onNodeWithText("Gerät hinzufügen").assertDoesNotExist()
        onNodeWithText("Gerätetypen ansehen").performClick()
        onNodeWithText("Gerätetypen ansehen").assertIsDisplayed()
        onNodeWithText("Gerät hinzufügen").assertDoesNotExist()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        onNodeWithText("Du kannst die Geräteliste ansehen.", substring = true).assertExists()
        onNodeWithText("Recht zur Geräteverwaltung anfragen").assertDoesNotExist()
        onNodeWithText("Fahrzeug").performScrollTo().performClick()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        onNodeWithText("Parke zuerst", substring = true).assertExists()
    }

    @Test
    fun setupReturnFromVehicle() = checkSetupReturn("Fahrzeug", DeviceGroup.Vehicle)

    @Test
    fun setupReturnFromSpeaker() = checkSetupReturn("Lautsprecher", DeviceGroup.Sound)

    @Test
    fun setupReturnDirect() = checkSetupReturn(null, null)

    private fun checkSetupReturn(label: String?, group: DeviceGroup?) = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply {
            select(LocationFilter("s1"))
            open(DevicePage.Add)
            proposal = LocationFilter("s2")
        }
        val stock = sampleInventory()
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected update") }) } }
        if (label != null) onNodeWithText(label).performScrollTo().performClick()
        onNodeWithText("Gerät koppeln").performScrollTo().performClick()
        runOnIdle {
            // The console calls back() when the user closes setup before a node reference is issued.
            assertThat(nav.back()).isTrue()
            assertThat(nav.page).isEqualTo(if (group == null) DevicePage.Add else DevicePage.Guide(group))
            assertThat(nav.proposal).isEqualTo(LocationFilter("s2"))
            assertThat(nav.chooseAfterSetup).isFalse()
        }
        if (group != null) onNodeWithText("Zurück").performClick()
        onNodeWithText("Büro").assertIsDisplayed()
        onNodeWithText("Zurück").performClick()
        runOnIdle {
            assertThat(nav.page).isEqualTo(DevicePage.List)
            assertThat(nav.filter).isEqualTo(LocationFilter("s1"))
        }
    }

    @Test
    fun setupReturnAfterIssuance() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply {
            select(LocationFilter("s1"))
            open(DevicePage.Add)
        }
        val stock = sampleInventory()
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Fahrzeug").performScrollTo().performClick()
        onNodeWithText("Gerät koppeln").performClick()
        runOnIdle { nav.afterSetup() }
        onNodeWithText("Hinweis schließen").assertIsDisplayed().performClick()
        runOnIdle {
            assertThat(nav.page).isEqualTo(DevicePage.List)
            assertThat(nav.proposal).isNull()
            assertThat(nav.filter).isNull()
            assertThat(nav.back()).isFalse()
        }
    }

    @Test
    fun setupReturnShowsOfferRoom() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = offered.copy(offers = listOf(
            offered.offers[0].copy(roomId = "a"),
            offered.offers[1].copy(siteId = "s2", room = "Küche"),
        ))
        val nav = InventoryNavigation(false).apply {
            select(LocationFilter("s1"))
            open(DevicePage.Add)
            afterSetup()
        }
        val link = InventoryMatch(stock, stock.offers.last(), connected = true)
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected update") }, link) } }
        onNodeWithText("TV · two · Büro · Küche · google-tv").assertIsDisplayed()
        onNodeWithText("Geräteangebot prüfen").performClick()
        onNodeWithText("Büro · Küche · Anbieter google-tv").assertIsDisplayed()
        onNodeWithText("Abbrechen").performScrollTo().performClick()
        onNodeWithText("TV · two · Büro · Küche · google-tv").assertIsDisplayed()
    }

    @Test
    fun setupReturnShowsLinkedRoom() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory()
        val nav = InventoryNavigation(false).apply { afterSetup() }
        val link = InventoryMatch(stock, stock.devices.first(), connected = false)
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected update") }, link) } }
        onNodeWithText("Lautsprecher · Atelier · Küche · Echo").assertIsDisplayed()
        onNodeWithText("Gerätedetails öffnen").performClick()
        onNodeWithText("Atelier · Küche").assertIsDisplayed()
    }

    @Test
    fun addDeviceOnlyProposesLocationAndRequiresDeliberateSetup() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { select(LocationFilter("s1")) }
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, null, {}, {}, { error("Unexpected assignment") }) } }
        onNodeWithText("Gerät hinzufügen").performScrollTo().performClick()
        onNodeWithText("Atelier").assertExists()
        onNodeWithText("Vorschlag für die Zuordnung").performClick()
        onNodeWithText("Büro").performClick()
        onNodeWithText("Netzwerk").performScrollTo().performClick()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Gerät koppeln").performScrollTo().performClick()
        runOnIdle {
            assertThat(nav.page).isEqualTo(DevicePage.Setup())
            assertThat(nav.proposal).isEqualTo(LocationFilter("s2"))
        }
    }

    @Test
    fun legacyRoomStaysVisibleUntilExplicitChange() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory().copy(devices = listOf(PersonalDevice("d", "TV", "television", "test", true, "s1", room = "Salon")))
        val nav = InventoryNavigation(false).apply { open(DevicePage.Move(stock.devices.single().selection)) }
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Salon").assertIsDisplayed()
        onNodeWithText("Raum").performClick()
        onNodeWithText("Ohne Raum").performClick()
        runOnIdle { assertThat(edits).isEmpty() }
        onNodeWithText("Speichern").performScrollTo().performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.Move("d", "s1", null)) }
    }

    @Test
    fun createFirstSiteReturnsToDevicesAndDoesNotAssignAutomatically() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory().copy(sites = emptyList(), rooms = emptyList(), devices = emptyList())
        val nav = InventoryNavigation(false)
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Standort anlegen").performClick()
        onNodeWithText("Name").performTextReplacement("Haus")
        onNodeWithText("Speichern").performScrollTo().performClick()
        onNodeWithText("Meine Geräte").assertIsDisplayed()
        runOnIdle {
            assertThat(edits).containsExactly(InventoryEdit.CreateSite("Haus"))
            assertThat(nav.filter).isNull()
        }
    }

    @Test
    fun creatingSiteFromSettingsDoesNotChangeTheHomeTab() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(true)
        val edits = mutableListOf<InventoryEdit>()
        var exits = 0
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, null, { exits++ }, {}, { edits.add(it) }) } }
        onNodeWithText("Standort anlegen").performScrollTo().performClick()
        onNodeWithText("Name").performTextReplacement("  Labor  ")
        onNodeWithText("Speichern").performScrollTo().performClick()
        onNodeWithText("Standorte und Räume").assertExists()
        onNodeWithText("Zurück").performClick()
        runOnIdle {
            assertThat(edits).containsExactly(InventoryEdit.CreateSite("Labor"))
            assertThat(exits).isEqualTo(1)
        }
    }

    @Test
    fun categoryRefreshFindsNewSharesAfterLocalSearchWithoutChoosingByNameOrSuggestedSite() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { select(LocationFilter("s2")) }
        val stock = androidx.compose.runtime.mutableStateOf(offered.copy(offers = emptyList()))
        var refreshes = 0
        val refresh = {
            refreshes++
            stock.value = offered.copy(revision = "fresh")
        }
        setContent { ElementTheme { InventoryView(stock.value, nav, true, null, {}, refresh, { error("Unexpected update") }) } }
        onNodeWithText("Gerät hinzufügen").performScrollTo().performClick()
        onNodeWithText("TV und Medien").performScrollTo().performClick()
        onNodeWithText("Google TV").performClick()
        onNodeWithText("Aktualisieren").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        runOnIdle { assertThat(refreshes).isEqualTo(0) }
        onNodeWithText("Aktualisieren").performClick()
        onNodeWithText("TV · one").assertIsDisplayed()
        onNodeWithText("TV · two").assertIsDisplayed()
        onNodeWithText("Bürolampe").assertDoesNotExist()
        onNodeWithText("Zu meinen Geräten hinzufügen").assertDoesNotExist()
        runOnIdle {
            assertThat(refreshes).isEqualTo(1)
            assertThat(nav.proposal).isEqualTo(LocationFilter("s2"))
        }
        onNodeWithText("TV · one").performClick()
        onNodeWithText("Atelier · Anbieter google-tv").assertIsDisplayed()
        onNodeWithText("Aktualisieren").assertDoesNotExist()
        onNodeWithText("Zu meinen Geräten hinzufügen").assertExists()
        runOnIdle { assertThat(nav.page).isEqualTo(DevicePage.Accept("one", "fresh", DeviceGroup.Media)) }
    }

    @Test
    fun offerRefreshStaysInTheCurrentListAndHonoursRevokedManagement() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Add) }
        val stock = androidx.compose.runtime.mutableStateOf(offered.copy(offers = emptyList()))
        var reads = 0
        val refresh = {
            reads++
            stock.value = offered.copy(revision = "rev$reads", canManage = reads == 1)
        }
        setContent { ElementTheme { InventoryView(stock.value, nav, false, null, {}, refresh, { error("Unexpected update") }) } }
        onNodeWithText("Aktualisieren").performClick()
        onNodeWithText("Für dich freigegeben").performClick()
        onNodeWithText("TV · one").assertExists()
        onNodeWithText("Aktualisieren").performClick()
        onNodeWithText("TV · one").assertDoesNotExist()
        onNodeWithText("Aktualisieren").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Für dich freigegeben").assertDoesNotExist()
        runOnIdle {
            assertThat(reads).isEqualTo(2)
            assertThat(nav.page).isEqualTo(DevicePage.Add)
        }
    }

    @Test
    @Config(qualifiers = "en-w412dp-h880dp", sdk = [35])
    fun tvSearchExplainsPhysicalConfirmationSeparatelyFromProfileRefresh() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Guide(DeviceGroup.Media)) }
        val stock = offered.copy(offers = emptyList())
        setContent { ElementTheme { InventoryView(stock, nav, false, null, {}, { error("Unexpected refresh") }, { error("Unexpected update") }) } }
        onNodeWithText("No devices in this category", substring = true).assertExists()
        onNodeWithText("Google TV").performClick()
        onNodeWithText("code shown on the TV", substring = true).assertIsDisplayed()
        onNodeWithText("Refresh").assertDoesNotExist()
        onNodeWithText("Add to my devices").assertDoesNotExist()
    }

    @Test
    fun currentPhoneMayOpenSetupFromVehicle() = checkVehicleSetup(restricted = false)

    @Test
    fun openVehiclePageCannotStartSetupAfterDowngrade() = checkVehicleSetup(restricted = true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun checkVehicleSetup(restricted: Boolean) = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        val page = """{"revision":"${"a".repeat(64)}","canManage":false,"sites":[],"rooms":[],"devices":[],"offers":[]}"""
        val gateway = PersonalInventoryTest.Gateway(page, page).apply { methods = setOf(LIST_INVENTORY, NODE_SETUP) }
        val model = inventoryModel(gateway, scope)
        model.show()
        scope.runCurrent()
        setContent { ElementTheme { AssistantConsoleScreen(ConsolePage.Inventory(false), model.content.collectAsState().value, model) {} } }
        onNodeWithText("Gerät hinzufügen").performScrollTo().performClick()
        onNodeWithText("Fahrzeug").performScrollTo().performClick()
        if (restricted) runOnIdle { gateway.methods = setOf(LIST_INVENTORY) }
        onNodeWithText("Gerät koppeln").performScrollTo().performClick()
        if (restricted) {
            runOnIdle { scope.runCurrent() }
            onNodeWithText("Comma 4").assertIsDisplayed()
            onNodeWithText("In der Nähe suchen").assertDoesNotExist()
            onNodeWithText("Gerät koppeln").assertDoesNotExist()
        } else {
            onNodeWithText("In der Nähe suchen").assertIsDisplayed()
            mainClock.advanceTimeBy(GATEWAY_SNAPSHOT_MS * 2)
            onNodeWithText("In der Nähe suchen").assertIsDisplayed()
        }
        runOnIdle {
            assertThat(gateway.calls.map { it.first }).containsExactlyElementsIn(List(if (restricted) 2 else 1) { LIST_INVENTORY })
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun categoryRefreshSurvivesLoadingOnlyForTheSameOperator() = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        fun page(key: String, offers: String = "") = """
            {"revision":"${key.repeat(64)}","canManage":true,"sites":[],"rooms":[],"devices":[],"offers":[$offers]}
        """.trimIndent()
        val share = """{"id":"tv","name":"Demo TV","kind":"television","provider":"test"}"""
        val gateway = PersonalInventoryTest.Gateway(page("a"), page("b", share), page("c", share))
        val screen = ConsolePage.Inventory(false)
        val model = inventoryModel(gateway, scope)
        model.show()
        scope.runCurrent()
        setContent { ElementTheme { AssistantConsoleScreen(screen, model.content.collectAsState().value, model) {} } }
        onNodeWithText("Gerät hinzufügen").performScrollTo().performClick()
        onNodeWithText("TV und Medien").performScrollTo().performClick()
        onNodeWithText("Aktualisieren").performClick()
        onNodeWithText("Google TV").assertDoesNotExist()
        runOnIdle { scope.runCurrent() }
        onNodeWithText("Google TV").assertIsDisplayed()
        onNodeWithText("Demo TV").assertIsDisplayed()
        runOnIdle { gateway.operatorId = "replacement" }
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle { scope.runCurrent() }
        onNodeWithText("Meine Geräte").assertIsDisplayed()
        onNodeWithText("Demo TV").assertDoesNotExist()
        runOnIdle {
            assertThat(gateway.calls).containsExactlyElementsIn(List(3) { LIST_INVENTORY to buildJsonObject {} })
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun detailRefreshReadsTheCurrentPathWithoutManagementAndNeverSwitchesToANamesake() = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        val gateway = PersonalInventoryTest.Gateway(
            chargerPage("stationary"), chargerPage("mobile"), chargerPage("unavailable"), chargerPage("stationary", id = "other"),
        )
        gateway.methods = setOf(LIST_INVENTORY)
        val model = inventoryModel(gateway, scope)
        model.show()
        scope.runCurrent()
        setContent { ElementTheme { AssistantConsoleScreen(ConsolePage.Inventory(false), model.content.collectAsState().value, model) {} } }
        onNodeWithText("Wallbox").performScrollTo().performClick()
        onNodeWithText("Stationäre Node verbunden.", substring = true).performScrollTo().assertIsDisplayed()
        for (next in listOf("Mobile Node verbunden.", "Keine passende Node verfügbar.", "Dieser Eintrag ist nicht mehr verfügbar.")) {
            onNodeWithText("Aktualisieren").performClick()
            onNodeWithText("Statuszugang beim letzten Abruf").assertDoesNotExist()
            runOnIdle { scope.runCurrent() }
            onNodeWithText(next, substring = true).performScrollTo().assertIsDisplayed()
            onNodeWithText("Stationäre Node verbunden.", substring = true).assertDoesNotExist()
        }
        onNodeWithText("Wallbox").assertDoesNotExist()
        runOnIdle {
            assertThat(gateway.calls).containsExactlyElementsIn(List(4) { LIST_INVENTORY to buildJsonObject {} })
        }
    }

    @Test
    fun detailRefreshRejectsChangedKind() = checkDetailRefresh("light", "demo", replaced = true)

    @Test
    fun detailRefreshRejectsChangedProvider() = checkDetailRefresh("switch", "other", replaced = true)

    @Test
    fun detailRefreshFollowsSameDevice() = checkDetailRefresh("switch", "demo", replaced = false)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun checkDetailRefresh(kind: String, provider: String, replaced: Boolean) = runAndroidComposeUiTest<ComponentActivity> {
        fun page(revision: String, site: String, type: String, source: String, path: String) = """
            {"revision":"${revision.repeat(64)}","canManage":true,"sites":[
                {"id":"home","name":"Wohnung","editable":true},{"id":"office","name":"Büro","editable":true}
            ],"rooms":[],"devices":[
                {"id":"desk","name":"Schreibtisch","kind":"$type","provider":"$source","siteId":"$site",
                 "editable":true,"agentGrants":["read"],"statusPath":"$path"}
            ]}
        """.trimIndent()
        val scope = TestScope()
        val gateway = PersonalInventoryTest.Gateway(
            page("a", "home", "switch", "demo", "stationary"), page("b", "office", kind, provider, "mobile"),
        )
        val model = inventoryModel(gateway, scope)
        model.show()
        scope.runCurrent()
        setContent { ElementTheme { AssistantConsoleScreen(ConsolePage.Inventory(false), model.content.collectAsState().value, model) {} } }
        onNodeWithText("Schreibtisch").performScrollTo().performClick()
        onNodeWithText("Stationäre Node verbunden.", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle { scope.runCurrent() }
        onNodeWithText("Stationäre Node verbunden.", substring = true).assertDoesNotExist()
        if (replaced) {
            onNodeWithText("Dieser Eintrag ist nicht mehr verfügbar.").assertIsDisplayed()
            onNodeWithText("Standort und Raum").assertDoesNotExist()
            onNodeWithText("Statuszugang beim letzten Abruf").assertDoesNotExist()
            onNodeWithText("Zurück").performClick()
            onNodeWithText("Schreibtisch").performScrollTo().performClick()
        }
        onNodeWithText("Büro").performScrollTo().assertIsDisplayed()
        onNodeWithText("Mobile Node verbunden.", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Standort und Raum").performScrollTo().performClick()
        onNodeWithText("Büro").performScrollTo().assertIsDisplayed()
        runOnIdle { assertThat(gateway.calls).containsExactlyElementsIn(List(2) { LIST_INVENTORY to buildJsonObject {} }) }
    }

    @Test
    fun assignmentCannotFollowReplacement() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = androidx.compose.runtime.mutableStateOf(sampleInventory())
        val nav = InventoryNavigation(false)
        setContent { ElementTheme { InventoryView(stock.value, nav, true, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Lautsprecher").performScrollTo().performClick()
        onNodeWithText("Standort und Raum").performScrollTo().performClick()
        onNodeWithText("Speichern").performScrollTo().assertIsDisplayed()
        runOnIdle {
            val current = stock.value
            stock.value = current.copy(revision = "later", devices = listOf(current.devices.first().copy(provider = "other")))
        }
        onNodeWithText("Dieser Eintrag ist nicht mehr verfügbar.").assertIsDisplayed()
        onNodeWithText("Speichern").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Dieser Eintrag ist nicht mehr verfügbar.").assertIsDisplayed()
        onNodeWithText("Standort und Raum").assertDoesNotExist()
    }

    @Test
    fun detailRefreshStaysOutOfTheAssignmentEditor() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Detail(sampleInventory().devices.first().selection)) }
        var reads = 0
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, false, null, {}, { reads++ }, { error("Unexpected update") }) } }
        onNodeWithText("Aktualisieren").performClick()
        onNodeWithText("Standort und Raum").performScrollTo().performClick()
        onNodeWithText("Aktualisieren").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Aktualisieren").assertIsDisplayed()
        runOnIdle { assertThat(reads).isEqualTo(1) }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun detailRefreshDropsTheSelectionWhenTheOperatorChangesEvenWithTheSameId() = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        val gateway = PersonalInventoryTest.Gateway(chargerPage("stationary"), chargerPage("mobile"))
        val model = inventoryModel(gateway, scope)
        model.show()
        scope.runCurrent()
        setContent { ElementTheme { AssistantConsoleScreen(ConsolePage.Inventory(false), model.content.collectAsState().value, model) {} } }
        onNodeWithText("Wallbox").performScrollTo().performClick()
        onNodeWithText("Stationäre Node verbunden.", substring = true).performScrollTo().assertIsDisplayed()
        runOnIdle { gateway.operatorId = "replacement" }
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle { scope.runCurrent() }
        onNodeWithText("Meine Geräte").assertIsDisplayed()
        onNodeWithText("Statuszugang beim letzten Abruf").assertDoesNotExist()
        onNodeWithText("Wallbox").performScrollTo().performClick()
        onNodeWithText("Mobile Node verbunden.", substring = true).performScrollTo().assertIsDisplayed()
        runOnIdle {
            assertThat(gateway.calls).containsExactlyElementsIn(List(2) { LIST_INVENTORY to buildJsonObject {} })
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun backgroundHidesDetailsAndResumeRequiresAFreshRead() = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val gateway = PersonalInventoryTest.Gateway(chargerPage("stationary"), chargerPage("mobile"))
        val model = inventoryModel(gateway, scope)
        model.show()
        scope.runCurrent()
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                ElementTheme { AssistantConsoleScreen(ConsolePage.Inventory(false), model.content.collectAsState().value, model) {} }
            }
        }
        onNodeWithText("Wallbox").performScrollTo().performClick()
        onNodeWithText("Stationäre Node verbunden.", substring = true).performScrollTo().assertIsDisplayed()
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        onNodeWithText("Wallbox").assertDoesNotExist()
        mainClock.advanceTimeBy(GATEWAY_SNAPSHOT_MS * 2)
        runOnIdle {
            assertThat(gateway.calls).hasSize(1)
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        onNodeWithText("Mobile Node verbunden.", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Stationäre Node verbunden.", substring = true).assertDoesNotExist()
        runOnIdle { assertThat(gateway.calls.map { it.first }).containsExactly(LIST_INVENTORY, LIST_INVENTORY) }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun withdrawnOfferClosesOpenConfirmationWithoutWriting() = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        fun page(key: String, row: String = "") = """
            {"revision":"${key.repeat(64)}","canManage":true,"sites":[],"rooms":[],"devices":[],"offers":[$row]}
        """.trimIndent()
        val offer = """{"id":"tv","name":"Demo TV","kind":"television","provider":"test"}"""
        val gateway = PersonalInventoryTest.Gateway(page("a", offer), page("b"))
        val model = inventoryModel(gateway, scope)
        model.show()
        scope.runCurrent()
        val before = model.content.value as ConsoleContent.Stock
        setContent { ElementTheme { AssistantConsoleScreen(ConsolePage.Inventory(false), model.content.collectAsState().value, model) {} } }
        onNodeWithText("Für dich freigegeben · 1").performScrollTo().performClick()
        onNodeWithText("Demo TV").performScrollTo().performClick()
        onNodeWithText("Zu meinen Geräten hinzufügen").performScrollTo().assertIsDisplayed()
        mainClock.advanceTimeBy(GATEWAY_SNAPSHOT_MS + 100)
        onNodeWithText("Diese Auswahl ist nicht mehr verfügbar.", substring = true).assertIsDisplayed()
        onNodeWithText("Demo TV").assertDoesNotExist()
        onNodeWithText("Zu meinen Geräten hinzufügen").assertDoesNotExist()
        runOnIdle {
            model.updateInventory(before, InventoryEdit.Accept("tv"))
            scope.runCurrent()
            assertThat(gateway.calls.map { it.first }).containsExactly(LIST_INVENTORY, LIST_INVENTORY)
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun revokedDeviceDisappearsFromOpenDetailWithoutTappingRefresh() = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        val gateway = PersonalInventoryTest.Gateway(chargerPage("stationary"), chargerPage("mobile", id = "replacement"))
        val model = inventoryModel(gateway, scope)
        model.show()
        scope.runCurrent()
        setContent { ElementTheme { AssistantConsoleScreen(ConsolePage.Inventory(false), model.content.collectAsState().value, model) {} } }
        onNodeWithText("Wallbox").performScrollTo().performClick()
        onNodeWithText("Stationäre Node verbunden.", substring = true).performScrollTo().assertIsDisplayed()
        mainClock.advanceTimeBy(GATEWAY_SNAPSHOT_MS + 100)
        onNodeWithText("Dieser Eintrag ist nicht mehr verfügbar.").assertIsDisplayed()
        onNodeWithText("Wallbox").assertDoesNotExist()
        onNodeWithText("Mobile Node verbunden.", substring = true).assertDoesNotExist()
        runOnIdle { assertThat(gateway.calls.map { it.first }).containsExactly(LIST_INVENTORY, LIST_INVENTORY) }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun unchangedReadPreservesDraftButDowngradeCancelsEditing() = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        val page = """{"revision":"${"a".repeat(64)}","canManage":true,"sites":[],"rooms":[],"devices":[]}"""
        val gateway = PersonalInventoryTest.Gateway(page, page, page, page)
        val model = inventoryModel(gateway, scope)
        model.show()
        scope.runCurrent()
        setContent { ElementTheme { AssistantConsoleScreen(ConsolePage.Inventory(false), model.content.collectAsState().value, model) {} } }
        onNodeWithText("Standort anlegen").performClick()
        onNodeWithText("Name").performTextReplacement("Entwurf")
        mainClock.advanceTimeBy(GATEWAY_SNAPSHOT_MS + 100)
        onNodeWithText("Entwurf").assertIsDisplayed()
        runOnIdle { gateway.methods = setOf(LIST_INVENTORY) }
        mainClock.advanceTimeBy(GATEWAY_SNAPSHOT_MS + 100)
        onNodeWithText("Speichern").assertDoesNotExist()
        onNodeWithText("Entwurf").assertDoesNotExist()
        runOnIdle { gateway.methods = setOf(LIST_INVENTORY, UPDATE_INVENTORY) }
        mainClock.advanceTimeBy(GATEWAY_SNAPSHOT_MS + 100)
        onNodeWithText("Entwurf").assertDoesNotExist()
        runOnIdle { assertThat(gateway.calls.map { it.first }).containsExactlyElementsIn(List(4) { LIST_INVENTORY }) }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun openDeviceIsClearedWhenTheOperatorChanges() = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        val gateway = PersonalInventoryTest.Gateway(chargerPage("stationary"), chargerPage("mobile"))
        val model = inventoryModel(gateway, scope)
        model.show()
        scope.runCurrent()
        setContent { ElementTheme { AssistantConsoleScreen(ConsolePage.Inventory(false), model.content.collectAsState().value, model) {} } }
        onNodeWithText("Wallbox").performScrollTo().performClick()
        runOnIdle { gateway.operatorId = "replacement" }
        mainClock.advanceTimeBy(GATEWAY_SNAPSHOT_MS + 100)
        onNodeWithText("Wallbox").assertDoesNotExist()
        onNodeWithText("Deine Geräteliste ist nicht verfügbar.", substring = true).assertIsDisplayed()
        runOnIdle { assertThat(gateway.calls.map { it.first }).containsExactly(LIST_INVENTORY) }
    }

    private fun chargerPage(path: String, id: String = "box"): String {
        val revision = if (id == "box") "a" else "b"
        return """
            {"revision":"${revision.repeat(64)}","canManage":false,"sites":[],"rooms":[],"devices":[
                {"id":"$id","name":"Wallbox","kind":"ev_charger","provider":"goe","editable":false,"agentGrants":["read"],"statusPath":"$path"}
            ]}
        """.trimIndent()
    }

    private fun inventoryModel(gateway: PersonalInventoryTest.Gateway, scope: TestScope): AssistantConsoleModel {
        val target = OperatorTarget(UserId("@me:test"), RoomId("!dm:test"), UserId("@bot:test"), DeviceId("G"))
        val access = object : AssistantOperatorAccess {
            override suspend fun currentTarget(account: UserId) = target
            override suspend fun isPaired(target: OperatorTarget) = true
            override suspend fun publicIdentity(target: OperatorTarget) = error("Unexpected identity request")
            override suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean) = error("Unexpected pairing")
            override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T = action(gateway)
        }
        val screen = ConsolePage.Inventory(false)
        return AssistantConsoleModel(access, AssistantInbox(access), target.account, target, screen, scope)
    }
}

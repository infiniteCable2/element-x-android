// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.tests.testutils.robolectric.RobolectricTest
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
    fun choosingAnOfferRequiresConfirmationAndIgnoresTheSetupLocation() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { select(LocationFilter("s1")) }
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(offered, nav, true, false, {}, {}, { edits.add(it) }) } }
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
    fun offersAreIndependentOfNodeSetupAndStaleConfirmationIsRemoved() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Add) }
        val state = androidx.compose.runtime.mutableStateOf(offered)
        setContent { ElementTheme { InventoryView(state.value, nav, false, false, {}, {}, { error("Unexpected update") }) } }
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
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, false, {}, {}, { edits.add(it) }) } }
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
    fun removingTheLocationNeedsExplicitSave() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false)
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, false, {}, {}, { edits.add(it) }) } }
        onNodeWithText("Lautsprecher").performClick()
        onNodeWithText("Standort und Raum").performClick()
        onNodeWithText("Standort").performClick()
        onNodeWithText("Ohne Standort").performClick()
        onAllNodesWithText("Küche").assertCountEquals(0)
        runOnIdle { assertThat(edits).isEmpty() }
        onNodeWithText("Speichern").performScrollTo().performClick()
        runOnIdle { assertThat(edits).containsExactly(InventoryEdit.Move("d1", null, null)) }
    }

    @Test
    fun noSitesNoRightsAndUnsupportedSetup() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory(false).copy(sites = emptyList(), rooms = emptyList(), devices = sampleInventory().devices.takeLast(1))
        val nav = InventoryNavigation(false)
        setContent { ElementTheme { InventoryView(stock, nav, false, false, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Steckdose").assertIsDisplayed()
        onNodeWithText("Standort anlegen").assertDoesNotExist()
        onNodeWithText("Gerät hinzufügen").performClick()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        onNodeWithText("Fahrzeug").performScrollTo().performClick()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        onNodeWithText("Parke zuerst", substring = true).assertExists()
    }

    @Test
    fun addDeviceOnlyProposesLocationAndRequiresDeliberateSetup() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { select(LocationFilter("s1")) }
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, false, {}, {}, { error("Unexpected assignment") }) } }
        onNodeWithText("Gerät hinzufügen").performScrollTo().performClick()
        onNodeWithText("Atelier").assertExists()
        onNodeWithText("Vorschlag für die Zuordnung").performClick()
        onNodeWithText("Büro").performClick()
        onNodeWithText("Netzwerk").performScrollTo().performClick()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Gerät koppeln").performScrollTo().performClick()
        runOnIdle {
            assertThat(nav.page).isEqualTo(DevicePage.Setup)
            assertThat(nav.proposal).isEqualTo(LocationFilter("s2"))
        }
    }

    @Test
    fun legacyRoomStaysVisibleUntilExplicitChange() = runAndroidComposeUiTest<ComponentActivity> {
        val stock = sampleInventory().copy(devices = listOf(PersonalDevice("d", "TV", "television", "test", true, "s1", room = "Salon")))
        val nav = InventoryNavigation(false).apply { open(DevicePage.Move("d")) }
        val edits = mutableListOf<InventoryEdit>()
        setContent { ElementTheme { InventoryView(stock, nav, true, false, {}, {}, { edits.add(it) }) } }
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
        setContent { ElementTheme { InventoryView(stock, nav, true, false, {}, {}, { edits.add(it) }) } }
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
        setContent { ElementTheme { InventoryView(sampleInventory(), nav, true, false, { exits++ }, {}, { edits.add(it) }) } }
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
}

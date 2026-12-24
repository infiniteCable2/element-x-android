// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "de-w412dp-h880dp", sdk = [35])
class GoogleTvSearchTest : RobolectricTest() {
    @Test
    fun localHintIsSeparateFromAcceptAndNodePairing() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.Add) }
        val stock = sampleInventory().copy(offers = listOf(DeviceOffer("one", "Test", "television", "test")))
        setContent { ElementTheme { InventoryView(stock, nav, true, null, {}, {}, { error("Unexpected update") }) } }
        onNodeWithText("Für dich freigegeben").assertExists()
        onNodeWithText("TV und Medien").performScrollTo().performClick()
        onNodeWithText("Google TV").performClick()
        onNodeWithText("Im WLAN suchen").assertIsDisplayed()
        onNodeWithText("Gerät koppeln").assertDoesNotExist()
        onNodeWithText("Zu meinen Geräten hinzufügen").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        runOnIdle { assertThat(nav.page).isEqualTo(DevicePage.Guide(DeviceGroup.Media)) }
        onNodeWithText("Zurück").performClick()
        onNodeWithText("Für dich freigegeben").assertExists()
    }

    @Test
    fun onlyExplicitSearchRunsAndBackgroundingClearsResultsWithoutResuming() = runAndroidComposeUiTest<ComponentActivity> {
        var starts = 0
        var stops = 0
        val show = mutableStateOf(true)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        setContent {
            ElementTheme {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    if (show.value) GoogleTvSearch {
                        flow {
                            starts++
                            try {
                                emit(listOf("Test TV"))
                                awaitCancellation()
                            } finally {
                                stops++
                            }
                        }
                    }
                }
            }
        }
        runOnIdle { assertThat(starts).isEqualTo(0) }
        onNodeWithText("Im WLAN suchen").performClick()
        onNodeWithText("Test TV").assertIsDisplayed()
        onNodeWithText("Suche beenden").performClick()
        onNodeWithText("Test TV").assertDoesNotExist()
        runOnIdle { assertThat(stops).isEqualTo(1) }
        onNodeWithText("Im WLAN suchen").performClick()
        onNodeWithText("Test TV").assertIsDisplayed()
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        onNodeWithText("Test TV").assertDoesNotExist()
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        onNodeWithText("Im WLAN suchen").assertIsDisplayed()
        runOnIdle {
            assertThat(starts).isEqualTo(2)
            assertThat(stops).isEqualTo(2)
        }
        onNodeWithText("Im WLAN suchen").performClick()
        onNodeWithText("Test TV").assertIsDisplayed()
        runOnIdle { show.value = false }
        runOnIdle { assertThat(stops).isEqualTo(3) }
    }

    @Test
    @Config(sdk = [31])
    fun oldAndroidExplainsLimitationWithoutStarting() = runAndroidComposeUiTest<ComponentActivity> {
        setContent { ElementTheme { GoogleTvSearch { error("Unexpected service discovery") } } }
        onNodeWithText("Android 13", substring = true).assertIsDisplayed()
        onNodeWithText("Im WLAN suchen").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "de-w360dp-h640dp", sdk = [31])
    fun hotspotSetupFindsNewOffersWithoutPhoneDiscoveryOrSelectingByName() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.GoogleTv) }
        val stock = mutableStateOf(sampleInventory().copy(offers = emptyList()))
        var reads = 0
        val refresh = {
            reads++
            stock.value = stock.value.copy(
                revision = "updated",
                offers = listOf(
                    DeviceOffer("one", "TV", "television", "google-tv", "s1"),
                    DeviceOffer("two", "TV", "television", "google-tv", "s2"),
                    DeviceOffer("desk", "Lamp", "light", "govee", "s2"),
                ),
            )
        }
        setContent { ElementTheme { InventoryView(stock.value, nav, false, null, {}, refresh, { error("No automatic changes") }) } }
        onNodeWithText("Hotspot", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Im WLAN suchen").assertDoesNotExist()
        runOnIdle { assertThat(reads).isEqualTo(0) }
        onNodeWithText("Freigaben prüfen").performScrollTo().performClick()
        runOnIdle {
            assertThat(reads).isEqualTo(1)
            assertThat(nav.page).isEqualTo(DevicePage.Guide(DeviceGroup.Media))
        }
        onNodeWithText("TV · one").assertIsDisplayed()
        onNodeWithText("TV · two").assertIsDisplayed()
        onNodeWithText("Lamp").assertDoesNotExist()
        onNodeWithText("Zu meinen Geräten hinzufügen").assertDoesNotExist()
        onNodeWithText("TV · two").performClick()
        runOnIdle { assertThat(nav.page).isEqualTo(DevicePage.Accept("two", "updated", DeviceGroup.Media)) }
    }

    @Test
    fun hotspotOfferCheckDisappearsWhenManagementIsRevoked() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.GoogleTv) }
        val stock = mutableStateOf(sampleInventory())
        setContent {
            ElementTheme {
                InventoryView(stock.value, nav, true, null, {}, { error("No automatic refresh") }, { error("No changes") })
            }
        }
        onNodeWithText("Freigaben prüfen").assertIsDisplayed()
        runOnIdle { stock.value = stock.value.copy(canManage = false) }
        onNodeWithText("Freigaben prüfen").assertDoesNotExist()
        onNodeWithText("keine vorhandenen Geräte übernehmen", substring = true).assertExists()
        onNodeWithText("Im WLAN suchen").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-w412dp-h880dp", sdk = [35])
    fun hotspotCheckAfterRevocationDoesNotShowOldShares() = runAndroidComposeUiTest<ComponentActivity> {
        val nav = InventoryNavigation(false).apply { open(DevicePage.GoogleTv) }
        val stock = mutableStateOf(sampleInventory().copy(offers = listOf(DeviceOffer("one", "Old TV", "television", "google-tv"))))
        val refresh = { stock.value = stock.value.copy(canManage = false) }
        setContent { ElementTheme { InventoryView(stock.value, nav, false, null, {}, refresh, { error("No changes") }) } }
        onNodeWithText("hotspot", substring = true).assertIsDisplayed()
        onNodeWithText("Check shared devices").performClick()
        onNodeWithText("Old TV").assertDoesNotExist()
        onNodeWithText("Refresh").assertDoesNotExist()
        runOnIdle { assertThat(nav.page).isEqualTo(DevicePage.Guide(DeviceGroup.Media)) }
    }

    @Test
    fun hotspotCheckStopsAnActivePhoneSearchAndClearsUnverifiedNames() = runAndroidComposeUiTest<ComponentActivity> {
        var checks = 0
        var stops = 0
        setContent {
            ElementTheme {
                GoogleTvSearch(onCheckOffers = { checks++ }) {
                    flow {
                        try {
                            emit(listOf("Local result"))
                            awaitCancellation()
                        } finally {
                            stops++
                        }
                    }
                }
            }
        }
        onNodeWithText("Im WLAN suchen").performClick()
        onNodeWithText("Local result").assertIsDisplayed()
        onNodeWithText("Freigaben prüfen").performClick()
        onNodeWithText("Local result").assertDoesNotExist()
        onNodeWithText("Im WLAN suchen").assertIsDisplayed()
        runOnIdle {
            assertThat(checks).isEqualTo(1)
            assertThat(stops).isEqualTo(1)
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package io.element.android.x.assistant

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.preferences.api.store.AssistantWifiGrant
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.tests.testutils.setSafeContent
import org.junit.Test
import org.robolectric.annotation.Config

@Config(application = Application::class, qualifiers = "de-w412dp-h1080dp")
class AssistantChargerAccessTest : RobolectricTest() {
    @Test
    fun onlyCurrentAccessPointCanBeAddedAndExistingBindingsCanBeRevokedOffline() = runAndroidComposeUiTest {
        val home = "a".repeat(64)
        val away = "b".repeat(64)
        val current = mutableStateOf<String?>(home)
        val original = AssistantWifiGrant.charger("000123", away)
        val added = AssistantWifiGrant.charger("000124", home)
        val grants = mutableStateOf(setOf(original))
        val changes = mutableListOf<Pair<AssistantWifiGrant, Boolean>>()
        setSafeContent {
            ElementTheme {
                Column {
                    GoEChargerSettings(
                        saved = setOf("000123", "000124"),
                        approved = mapOf(home to "Mesh", away to "Mesh"),
                        currentKey = current.value,
                        grants = grants.value,
                        onSave = { _, _ -> error("Unexpected charger edit") },
                        onGrant = { grant, enabled ->
                            changes += grant to enabled
                            grants.value = if (enabled) grants.value + grant else grants.value - grant
                        },
                    )
                }
            }
        }
        onAllNodesWithText("Mesh · Zugangspunkt AAAAAA").assertCountEquals(2)
        onNodeWithText("Mesh · Zugangspunkt BBBBBB").assertIsDisplayed()
        onNodeWithText("Wallbox 000124 hier erlauben").performClick()
        runOnIdle {
            assertThat(changes).containsExactly(added to true)
            current.value = away
        }
        onAllNodesWithText("Mesh · Zugangspunkt BBBBBB").assertCountEquals(2)
        onNodeWithText("Freigabe entfernen").performClick()
        runOnIdle {
            assertThat(changes).containsExactly(added to true, added to false).inOrder()
            current.value = null
        }
        onNodeWithText("Wallbox 000124 hier erlauben").assertDoesNotExist()
        onNodeWithText("Wallbox 000123 hier erlauben").assertDoesNotExist()
        onNodeWithText("Freigabe entfernen").performClick()
        runOnIdle {
            assertThat(changes.last()).isEqualTo(original to false)
            assertThat(grants.value).isEmpty()
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "de")
class SetupNavigationTest : RobolectricTest() {
    @Test
    fun onlyExplicitSelectionUsesTheManualPath() = runAndroidComposeUiTest<ComponentActivity> {
        val selections = mutableListOf<String>()
        val endpoint = "192.168.10.2:8443"
        setContent {
            var stage by remember { mutableStateOf(SetupStage.Choose) }
            ElementTheme {
                NodeSetupPanel(
                    stage, "@assistant:example.org", null, { stage = SetupStage.Choose }, { stage = it },
                    { selections.add(it) }, search = SearchState.Searching(listOf(endpoint)),
                )
            }
        }
        onNodeWithText("In der Nähe suchen").performScrollTo().assertHasClickAction().performClick()
        onNodeWithText(endpoint).performScrollTo().assertIsDisplayed()
        runOnIdle { assertThat(selections).isEmpty() }
        onNodeWithText(endpoint).performClick()
        runOnIdle { assertThat(selections).containsExactly(endpoint) }
        onNodeWithText("Anderen Weg wählen").performScrollTo().performClick()
        onNodeWithText("Gerät ins WLAN bringen").performScrollTo().performClick()
        onNodeWithText("ESP32-Netzwerkgerät").performScrollTo().performClick()
        onNodeWithText("keinen Gateway-Code", substring = true).performScrollTo().assertIsDisplayed()
        runOnIdle { assertThat(selections).hasSize(1) }
    }
}

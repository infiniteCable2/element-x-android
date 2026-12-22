// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "de")
class StatusCardTest : RobolectricTest() {
    @Test
    fun connectionIsNotVoiceAccessAndALostResponseClearsSuccess() = runAndroidComposeUiTest<ComponentActivity> {
        val state = mutableStateOf<NodeStatus>(NodeStatus.Verified(true, true, true, false))
        var reads = 0
        setContent {
            ElementTheme {
                StatusCard(state.value) {
                    reads++
                    state.value = NodeStatus.Unknown
                }
            }
        }
        onAllNodesWithText("Ja", useUnmergedTree = true).assertCountEquals(3)
        onAllNodesWithText("Nein", useUnmergedTree = true).assertCountEquals(1)
        onNodeWithText("Status erneut prüfen").performClick()
        onNodeWithText("Status unbestätigt", substring = true).assertExists()
        onAllNodesWithText("Ja", useUnmergedTree = true).assertCountEquals(0)
        runOnIdle { assertThat(reads).isEqualTo(1) }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "de-w360dp-h640dp")
class ManagementKeyCheckTest : RobolectricTest() {
    private val offered = ManagementOffer("operator", setOf(MANAGEMENT_STATUS), "active")

    @Test
    fun unknownChangedAndDeclinedKeysShowOnlySetup() {
        assertThat(offered.sections(null)).containsExactly(ManagementSection.Key)
        assertThat(offered.sections("new")).containsExactly(ManagementSection.Key)
        assertThat(offered.copy(confirmedKey = null).sections(null)).containsExactly(ManagementSection.Key)
        assertThat(offered.copy(confirmedKey = null).sections("active")).containsExactly(ManagementSection.Key)
    }

    @Test
    fun checkedKeyNeverAddsMethodsOutsideTheCurrentOffer() {
        assertThat(offered.sections("active")).containsExactly(ManagementSection.Key, ManagementSection.Gateway)
        assertThat(offered.copy(methods = emptySet()).sections("active")).containsExactly(ManagementSection.Key)
    }

    @Test
    fun preparingTheScreenNeverStartsAuthentication() = runAndroidComposeUiTest<ComponentActivity> {
        val known = mutableStateOf(false)
        var requests = 0
        setContent {
            ElementTheme {
                Column { ManagementKeyCheck(known.value) { requests++ } }
            }
        }
        onNodeWithText("Vergleiche beide Fingerabdrücke", substring = true).assertIsDisplayed()
        runOnIdle { assertThat(requests).isEqualTo(0) }
        onNodeWithText("Freigabe prüfen").performClick()
        runOnIdle {
            assertThat(requests).isEqualTo(1)
            known.value = true
        }
        onNodeWithText("Die letzte Anmeldung", substring = true).assertIsDisplayed()
        onNodeWithText("Vergleiche beide Fingerabdrücke", substring = true).assertDoesNotExist()
        runOnIdle { assertThat(requests).isEqualTo(1) }
    }
}

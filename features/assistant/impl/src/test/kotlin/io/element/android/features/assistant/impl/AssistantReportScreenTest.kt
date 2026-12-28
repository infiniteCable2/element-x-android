// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.GatewayReport
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Config(qualifiers = "de-w360dp-h640dp")
class AssistantReportScreenTest : RobolectricTest() {
    @Test
    fun deniedAccessRequiresRefreshInsteadOfNewPairing() = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        val target = OperatorTarget(UserId("@me:test"), RoomId("!dm:test"), UserId("@bot:test"), DeviceId("G"))
        val normal = AssistantConsoleModelTest.Access(target) {
            """{"agents":[{"id":"atlas","name":"Atlas","model":{"primary":"example"}}]}"""
        }
        var allowed = false
        var attempts = 0
        val access = object : AssistantOperatorAccess by normal {
            override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T {
                attempts++
                if (!allowed) throw OperatorSignInDenied()
                return normal.withSession(target, action)
            }
        }
        val page = ConsolePage.Report(GatewayReport.Agents)
        val inbox = AssistantInbox(access)
        val model = AssistantConsoleModel(access, inbox, target.account, target, page, scope)
        for (requested in listOf(ConsolePage.Inbox, ConsolePage.Devices, ConsolePage.Inventory(false), page)) {
            model.show(requested)
            scope.runCurrent()
            assertThat(model.content.value).isEqualTo(ConsoleContent.SignInDenied)
        }
        assertThat(inbox.state.value.items).isNull()
        setContent { ElementTheme { AssistantConsoleScreen(page, model.content.collectAsState().value, model) {} } }
        onNodeWithText("Das Gateway hat die Anmeldung abgelehnt", substring = true).assertIsDisplayed()
        onNodeWithText("Persönliche Kopplung erneuern").assertDoesNotExist()
        onNodeWithText("Genehmigte Geräteverwaltung wiederherstellen").assertDoesNotExist()
        onNodeWithText("Atlas").assertDoesNotExist()
        runOnIdle {
            assertThat(attempts).isEqualTo(4)
            allowed = true
        }
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle {
            scope.runCurrent()
            assertThat(attempts).isEqualTo(5)
        }
        onNodeWithText("Atlas").assertIsDisplayed()
        onNodeWithText("Das Gateway hat die Anmeldung abgelehnt", substring = true).assertDoesNotExist()
        runOnIdle { scope.advanceTimeBy(60_001) }
    }

    @Test
    fun expiredReportHidesAgentAndModelUntilAnAuthorizedRefresh() = runAndroidComposeUiTest<ComponentActivity> {
        val scope = TestScope()
        val target = OperatorTarget(UserId("@me:test"), RoomId("!dm:test"), UserId("@bot:test"), DeviceId("G"))
        var requests = 0
        val access = AssistantConsoleModelTest.Access(target) {
            check(++requests == 1) { "Access revoked" }
            """{"agents":[{"id":"atlas","name":"Atlas","model":{"primary":"example"}}]}"""
        }
        val page = ConsolePage.Report(GatewayReport.Agents)
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, page, scope)
        model.show()
        scope.runCurrent()
        setContent { ElementTheme { AssistantConsoleScreen(page, model.content.collectAsState().value, model) {} } }
        onNodeWithText("Atlas").assertIsDisplayed()
        onNodeWithText("example").assertIsDisplayed()
        runOnIdle {
            scope.advanceTimeBy(60_000)
            scope.runCurrent()
            assertThat(requests).isEqualTo(1)
        }
        onNodeWithText("Atlas").assertDoesNotExist()
        onNodeWithText("example").assertDoesNotExist()
        onNodeWithText("Dieser Bericht wird nach einer Minute", substring = true).assertIsDisplayed()
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle {
            scope.runCurrent()
            assertThat(requests).isEqualTo(2)
        }
        onNodeWithText("Der Gateway-Status ist unklar", substring = true).assertIsDisplayed()
        onNodeWithText("Atlas").assertDoesNotExist()
        onNodeWithText("example").assertDoesNotExist()
    }
}

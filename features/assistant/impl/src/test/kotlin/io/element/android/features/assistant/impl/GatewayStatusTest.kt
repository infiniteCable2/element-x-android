/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "de-w320dp-h640dp")
class GatewayStatusTest : RobolectricTest() {
    private val sample = """
        {"sampledAtMs":1700000000000,
         "readiness":{"uptimeMs":91234,"coreReady":true,"ready":false,"failing":1,"degraded":1,
            "suppressed":1,"stateDatabaseFailure":false,"agentDatabaseRefusals":0},
         "model":{"degraded":true,"pendingAgents":1},
         "eventLoop":{"degraded":true,"delayP99Ms":25},"rssBytes":268435456,
         "recentCrashes":1,"hotReload":true,"configState":"settled"}
    """.trimIndent()

    private fun parse(json: String) = decodeGatewayStatus(Json.parseToJsonElement(json))

    @Test
    fun onlyRequestsTheOfferedMethodWithoutAnyProbeOptions() = runTest {
        val link = object : AssistantOperatorSession {
            override var methods = emptySet<String>()
            override var controlUiUrl: String? = null
            var calls = 0
            override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(sample).also {
                calls++
                assertThat(method).isEqualTo("users.management.status")
                assertThat(parameters).isEmpty()
            }
        }
        assertThat(runCatching { readGatewayStatus(link) }.isFailure).isTrue()
        assertThat(link.calls).isEqualTo(0)
        link.methods = setOf(MANAGEMENT_STATUS)
        assertThat(readGatewayStatus(link)).isEqualTo(parse(sample))
        assertThat(link.calls).isEqualTo(1)
        link.controlUiUrl = "https://gateway.example.org/"
        assertThat(readGatewayStatus(link)).isEqualTo(parse(sample).copy(dashboard = link.controlUiUrl))
        assertThat(link.calls).isEqualTo(2)
    }

    @Test
    fun rejectsRawReasonsInconsistentReadinessAndInvalidValues() {
        for (invalid in listOf(
            sample.replace("settled", "unknown"),
            sample.replace("\"settled\"", "true"),
            sample.replace(",\"configState\":\"settled\"", ""),
            sample.replace("\"recentCrashes\":1", "\"recentCrashes\":-1"),
            sample.replace("\"ready\":false", "\"ready\":true"),
            sample.replace("\"failing\":1", "\"failing\":0,\"reason\":\"private\""),
            sample.replace("\"hotReload\":true", "\"hotReload\":\"true\""),
            sample.replace("\"pendingAgents\":1", "\"pendingAgents\":[\"private\"]"),
            sample.replace("\"rssBytes\":268435456", "\"rssBytes\":\"268435456\""),
            sample.replace("\"uptimeMs\":91234,", ""),
        )) {
            assertThat(runCatching { parse(invalid) }.isFailure).isTrue()
        }
    }

    @Test
    fun distinguishesCoreReadinessFromOverallFailure() = runAndroidComposeUiTest<ComponentActivity> {
        val status = parse(sample)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { GatewayStatusFields(status) }
            }
        }
        onNodeWithText("Bereit").assertIsDisplayed()
        onNodeWithText("Nicht bereit").assertIsDisplayed()
        onNodeWithText("Verzögerung P99 25 ms", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("256 MiB").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun showsPendingRestartEvenWithHotReloadEnabled() = runAndroidComposeUiTest<ComponentActivity> {
        assertThat(parse(sample).configState).isEqualTo(GatewayStatus.ConfigState.Settled)
        assertThat(parse(sample.replace("settled", "unsettled")).configState).isEqualTo(GatewayStatus.ConfigState.Unsettled)
        val pending = parse(sample.replace("settled", "restart_pending")).copy(dashboard = "https://gateway.example.org/")
        assertThat(pending.hotReload).isTrue()
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { GatewayStatusFields(pending) }
            }
        }
        onNodeWithText("Gateway-Dashboard öffnen").performScrollTo().assertIsDisplayed()
        onNodeWithText("Neustart offen").performScrollTo().assertIsDisplayed()
        onNodeWithText("Vor erneutem Speichern den aktuellen Stand prüfen.").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun absentTelemetryNeverLooksHealthy() = runAndroidComposeUiTest<ComponentActivity> {
        val status = parse("""
            {"sampledAtMs":1700000000000,"readiness":null,"model":null,"eventLoop":null,
             "recentCrashes":0,"rssBytes":null,"hotReload":null,"configState":null}
        """)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { GatewayStatusFields(status) }
            }
        }
        onNodeWithText("Gateway-Dashboard öffnen").assertDoesNotExist()
        onNodeWithText("Bereit").assertDoesNotExist()
        onAllNodesWithText("Nicht verfügbar").assertCountEquals(6)
    }
}

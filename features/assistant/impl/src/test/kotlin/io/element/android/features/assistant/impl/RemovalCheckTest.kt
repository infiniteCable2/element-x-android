/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
class RemovalCheckTest : RobolectricTest() {
    private val cursor = "46e16f4a-32ed-4e31-b112-601521f1fb75"
    private val row = """{"agentId":"demo","state":"complete"}"""
    private val agent = """{"kind":"agent","id":"demo","origin":"default","name":"Vega"}"""
    private val other = agent.replace("demo", "survivor")
    private val first = """{"entries":[$other]}"""

    private fun journal(entries: String) = """{"sampledAtMs":1700000000000,"entries":[$entries]}"""

    private class Link(vararg pages: String) : AssistantOperatorSession {
        override var operatorId = "operator"
        override var channelAccountId = "account"
        override var methods = setOf(MANAGEMENT_IMPACT, MANAGEMENT_DIRECTORY)
        val sent = mutableListOf<Pair<String, String>>()
        private val responses = pages.iterator()

        override suspend fun request(method: String, parameters: JsonObject) = run {
            sent.add(method to parameters.toString())
            Json.parseToJsonElement(responses.next())
        }
    }

    private val check = RemovalCheck("demo", Link())

    @Test
    fun readsOnlyJournalAndDirectoryThroughTheNewSession() = runTest {
        val link = Link(journal(row), first)
        assertThat(check.read(link)).isEqualTo(RemovalSample(1700000000000L, AgentDeletions.State.Complete, false))
        assertThat(link.sent).containsExactly(
            MANAGEMENT_IMPACT to """{"view":"agentDeletions"}""",
            MANAGEMENT_DIRECTORY to "{}",
        ).inOrder()
    }

    @Test
    fun detectsReusedIdOnSecondPageEvenWithCompletedJournal() = runTest {
        val rows = (1..4).joinToString(",") { other.replace("survivor", "other$it") }
        val link = Link(journal(row), """{"entries":[$rows],"next":"$cursor"}""", """{"entries":[$agent]}""")
        assertThat(check.read(link)).isEqualTo(RemovalSample(1700000000000L, AgentDeletions.State.Complete, true))
        assertThat(link.sent.last()).isEqualTo(MANAGEMENT_DIRECTORY to """{"after":"$cursor"}""")
    }

    @Test
    fun neverInfersCompletionFromAbsenceOrOtherAgents() = runTest {
        assertThat(check.read(Link(journal(row.replace("demo", "other")), first)).journal).isNull()
        for (state in listOf(AgentDeletions.State.Pending, AgentDeletions.State.Template)) {
            val current = journal(row.replace("complete", state.name.lowercase()))
            assertThat(check.read(Link(current, first)).journal).isEqualTo(state)
        }
    }

    @Test
    fun refusesOtherIdentitiesAndMissingMethodsBeforeReading() = runTest {
        for (link in listOf(
            Link().apply { channelAccountId = "other" },
            Link().apply { operatorId = "other" },
            Link().apply { methods = setOf(MANAGEMENT_DIRECTORY) },
            Link().apply { methods = setOf(MANAGEMENT_IMPACT) },
        )) {
            assertThat(runCatching { check.read(link) }.isFailure).isTrue()
            assertThat(link.sent).isEmpty()
        }
    }

    @Test
    fun discardsPartialReadAndAllowsOnlyFreshLookup() = runTest {
        val interrupted = Link(journal(row))
        assertThat(runCatching { check.read(interrupted) }.isFailure).isTrue()
        assertThat(check.read(Link(journal(""), first)).journal).isNull()
    }

    @Test
    fun missingReadAccessStillOffersAnExit() = runAndroidComposeUiTest<ComponentActivity> {
        var closed = false
        setContent {
            ElementTheme {
                Column { RemovalCheckFields("demo", null, null) { closed = true } }
            }
        }
        onNodeWithText("Aktuellen Stand prüfen").assertDoesNotExist()
        onNodeWithText("Zur Personen- und Agentenverwaltung").performClick()
        assertThat(closed).isTrue()
    }

    @Test
    fun showsBothFindingsAndOnlyChecksOnDemand() = runAndroidComposeUiTest<ComponentActivity> {
        var calls = 0
        var closed = false
        var sample by mutableStateOf<RemovalSample?>(null)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RemovalCheckFields("demo", sample, {
                        calls++
                        sample = RemovalSample(1700000000000L, AgentDeletions.State.Complete, true)
                    }, { closed = true })
                }
            }
        }
        onNodeWithText("demo").assertDoesNotExist()
        assertThat(calls).isEqualTo(0)
        onNodeWithText("Aktuellen Stand prüfen").performScrollTo().performClick()
        onNodeWithText("demo").performScrollTo().assertIsDisplayed()
        onNodeWithText("Bereinigung abgeschlossen").performScrollTo().assertIsDisplayed()
        onNodeWithText("Diese Kennung steht im Verzeichnis.").performScrollTo().assertIsDisplayed()
        onNodeWithText("Agent entfernt. Lade das Verzeichnis neu.").assertDoesNotExist()
        onNodeWithText("Für diese Entfernung fehlt die Bestätigung.").assertDoesNotExist()
        onNodeWithText("Prüfergebnis für diese Agentenkennung").performScrollTo().assertIsDisplayed()
        onNodeWithText("Zur Personen- und Agentenverwaltung").performScrollTo().performClick()
        assertThat(calls).isEqualTo(1)
        assertThat(closed).isTrue()
    }
}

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
class AgentDeletionsTest : RobolectricTest() {
    private val cursor = "46e16f4a-32ed-4e31-b112-601521f1fb75"
    private val row = """{"agentId":"demo","state":"pending"}"""
    private val batch = (1..32).joinToString(",") { row.replace("demo", "demo$it") }

    private fun page(entries: String, next: Boolean = false): String {
        val more = if (next) ""","next":"$cursor"""" else ""
        return """{"sampledAtMs":1700000000000,"entries":[$entries]$more}"""
    }

    private class Link(vararg pages: String) : AssistantOperatorSession {
        override var methods = setOf(MANAGEMENT_IMPACT)
        private val responses = pages.iterator()
        val sent = mutableListOf<JsonObject>()

        override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(responses.next()).also {
            assertThat(method).isEqualTo(MANAGEMENT_IMPACT)
            sent.add(parameters)
        }
    }

    @Test
    fun readsOnlyTheOfferedJournalAndKeepsOneSampleAcrossPages() = runTest {
        val link = Link(page(batch, true), page(row))
        val data = readAgentDeletions(link)
        assertThat(data.entries).hasSize(33)
        assertThat(data.entries["demo"]).isEqualTo(AgentDeletions.State.Pending)
        assertThat(link.sent).containsExactly(
            Json.parseToJsonElement("""{"view":"agentDeletions"}"""),
            Json.parseToJsonElement("""{"view":"agentDeletions","after":"$cursor"}"""),
        ).inOrder()
        val blocked = Link(page(""))
        blocked.methods = emptySet()
        assertThat(runCatching { readAgentDeletions(blocked) }.isFailure).isTrue()
        assertThat(blocked.sent).isEmpty()
        assertThat(readAgentDeletions(Link(page(""))).entries).isEmpty()
    }

    @Test
    fun rejectsMixedSnapshotsDuplicatedAgentsAndUnexpectedDetails() = runTest {
        for (invalid in listOf(
            Link(page(batch, true), page(row).replace("17000", "16000")),
            Link(page(batch, true), page(row.replace("demo", "demo1"))),
            Link(page(row, true)),
            Link(page(row.replace("pending", "failed"))),
            Link(page(row.replace("demo", "a/path"))),
            Link(page(row.dropLast(1) + ""","operationId":"private"}""")),
            Link(page("").replace("[]", "null")),
        )) {
            assertThat(runCatching { readAgentDeletions(invalid) }.isFailure).isTrue()
        }
    }

    @Test
    fun showsPendingAndTemplateCasesWithMoreRowsOnSmallScreens() = runAndroidComposeUiTest<ComponentActivity> {
        val rows = linkedMapOf("demo" to AgentDeletions.State.Pending, "old" to AgentDeletions.State.Template)
        for (i in 1..7) rows["retired-$i"] = AgentDeletions.State.Complete
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentDeletionFields(AgentDeletions(1700000000000L, rows)) }
            }
        }
        onNodeWithText("Starte die Entfernung nicht erneut.", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Bereinigung offen").performScrollTo().assertIsDisplayed()
        onNodeWithText("Entfernung über die Vorlage prüfen").performScrollTo().assertIsDisplayed()
        onNodeWithText("retired-7").assertDoesNotExist()
        onNodeWithText("Weitere Entfernungen anzeigen").performScrollTo().performClick()
        onNodeWithText("retired-7").performScrollTo().assertIsDisplayed()
        onNodeWithText("Weitere Entfernungen anzeigen").assertDoesNotExist()
    }
}

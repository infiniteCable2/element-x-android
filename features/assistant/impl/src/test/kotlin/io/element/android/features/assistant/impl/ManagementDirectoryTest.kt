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
class ManagementDirectoryTest : RobolectricTest() {
    private val cursor = "0e567476-cc70-4c79-8f3c-6e45001c7a86"
    private val member = """{"kind":"person","id":"p1","updatedAt":123,"name":"Robin","self":false,"owner":false,"pending":true,"assignedRole":"reader","role":"reader","roleSource":"assigned","agents":["main"],"more":0}"""
    private val agent = """{"kind":"agent","id":"main","name":"Nova","origin":"default","model":"provider/model:1"}"""
    private val first = """{"entries":[$member,$agent,{"kind":"agent","id":"a","origin":"external"},{"kind":"agent","id":"b","origin":"agent"}],"next":"$cursor"}"""

    private class Link(vararg val pages: String) : AssistantOperatorSession {
        override var methods = setOf(MANAGEMENT_DIRECTORY)
        val requests = mutableListOf<JsonObject>()
        override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(pages[requests.size]).also {
            check(method == MANAGEMENT_DIRECTORY)
            requests.add(parameters)
        }
    }

    @Test
    fun loadsOnlyWithConfirmationMethodAndFollowsServerCursor() = runTest {
        val link = Link(first, """{"entries":[{"kind":"agent","id":"c","origin":"default"}]}""")
        link.methods = emptySet()
        check(runCatching { readManagementDirectory(link) }.isFailure)
        assertThat(link.requests).isEmpty()
        link.methods = setOf(MANAGEMENT_DIRECTORY)
        val view = readManagementDirectory(link)
        assertThat(link.requests.map { it.toString() }).containsExactly("{}", """{"after":"$cursor"}""").inOrder()
        assertThat(view.people.single().agents).containsExactly("main")
        assertThat(view.agents.map { it.id }).containsExactly("main", "a", "b", "c").inOrder()
    }

    @Test
    fun rejectsDuplicatesPrivateFieldsMalformedPagesAndAmbiguousAssignments() = runTest {
        val malformed = listOf(
            "$member,$member",
            member.replace("Robin", "Line\nBreak"),
            member.replace("false", "0"),
            member.replace("reader", "other").replaceFirst("other", "reader"),
            member.replace(""""more":0""", """"more":2"""),
            member.replace(""""more":0""", """"more":0,"allAgents":true"""),
            agent.dropLast(1) + ""","token":"unexpected"}""",
            agent.replace("provider/model:1", "https://example.test"),
            agent.replace("default", "external"),
        )
        for (row in malformed) {
            val link = Link("""{"entries":[$row]}""")
            assertThat(runCatching { readManagementDirectory(link) }.isFailure).isTrue()
        }
        val link = Link(first, first.replace("p1", "p2").replace("main", "other").replace(""""a"""", """"z"""").replace(""""b"""", """"y""""))
        check(runCatching { readManagementDirectory(link) }.isFailure)
        assertThat(link.requests).hasSize(2)
    }

    @Test
    fun keepsEveryConfiguredAgentOnItsOwnProfileAcrossPageBoundaries() = runTest {
        val ids = (0..34).map { "helper-$it" }
        val chunks = ids.chunked(8).mapIndexed { index, names ->
            val start = index * 8
            val agents = names.joinToString(",") { "\"$it\"" }
            val fields = """"agents":[$agents],"more":${ids.size - start - names.size}"""
            if (start == 0) {
                member.replace(""""agents":["main"],"more":0""", fields)
            } else {
                """{"kind":"agentAccess","id":"p1","offset":$start,$fields}"""
            }
        }
        val page = """{"entries":[${chunks.take(4).joinToString(",")}],"next":"$cursor"}"""
        val second = member.replace("p1", "p2")
        val end = """{"entries":[${chunks.last()},$second,$agent]}"""
        val view = readManagementDirectory(Link(page, end))
        assertThat(view.people.map { it.id }).containsExactly("p1", "p2").inOrder()
        assertThat(view.people.first().agents).containsExactlyElementsIn(ids).inOrder()
        assertThat(view.people.first().more).isEqualTo(0)
        assertThat(view.people.last().agents).containsExactly("main")
        assertThat(view.agents.single().id).isEqualTo("main")
    }

    @Test
    fun showsAndCollapsesOnlyTheSelectedProfilesAgentList() = runAndroidComposeUiTest<ComponentActivity> {
        val ids = (0..34).map { "helper-$it" }
        val person = ManagementDirectory.Person("p1", "Robin", false, false, false, "shared", "shared", "assigned", false, ids, 0, 123)
        val other = person.copy(id = "p2", agents = (0..9).map { "second-$it" })
        val view = ManagementDirectory(listOf(person, other), emptyList())
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { DirectoryFields(view) }
            }
        }
        onNodeWithText("helper-34", substring = true).assertDoesNotExist()
        onNodeWithText("Alle 35 Agenten anzeigen").performScrollTo().performClick()
        onNodeWithText(ids.joinToString()).performScrollTo().assertIsDisplayed()
        onNodeWithText("second-9", substring = true).assertDoesNotExist()
        onNodeWithText("Weniger Agenten anzeigen").performScrollTo().performClick()
        onNodeWithText("helper-34", substring = true).assertDoesNotExist()
        onNodeWithText("Alle 10 Agenten anzeigen").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun refusesIncompleteReorderedAndMixedAgentAssignments() = runTest {
        val start = member.replace(""""main"""", """"a","b","c","d","e","f","g","h"""").replace(""""more":0""", """"more":1""")
        val last = """{"kind":"agentAccess","id":"p1","offset":8,"agents":["i"],"more":0}"""
        for (invalid in listOf(
            start,
            last,
            "$start,$agent,$last",
            "$start,$last,$last",
            "$start," + last.replace("p1", "p2"),
            "$start," + last.replace("8", "7"),
            "$start," + last.replace(""""i"""", """"a""""),
            "$start," + last.replace(""""i"""", """"i","j""""),
            "$start," + last.replace(""""more":0""", """"more":1"""),
            "$start," + last.dropLast(1) + ""","extra":false}""",
        )) {
            val link = Link("""{"entries":[$invalid]}""")
            assertThat(runCatching { readManagementDirectory(link) }.isFailure).isTrue()
        }
    }


    @Test
    fun showsPendingProfileAndInheritedModelOnNarrowScreens() = runAndroidComposeUiTest<ComponentActivity> {
        val view = ManagementDirectory(
            people = listOf(ManagementDirectory.Person("p1", "Robin", false, false, true, "reader", "reader", "assigned", false, listOf("main"), 0, 123)),
            agents = listOf(ManagementDirectory.Agent("main", "Nova", "provider/model:1", "default")),
        )
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { DirectoryFields(view) }
            }
        }
        for (text in listOf("Robin", "Einrichtung offen", "Zugewiesene Rolle", "Nova", "Standardmodell", "provider/model:1")) {
            onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
    }
}

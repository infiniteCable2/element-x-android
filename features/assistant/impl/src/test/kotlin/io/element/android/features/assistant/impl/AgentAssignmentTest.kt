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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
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
class AgentAssignmentTest : RobolectricTest() {
    private val id = "550e8400-e29b-41d4-a716-446655440000"
    private val member = ManagementDirectory.Person("p1", "Robin", false, false, false, "member", "member", "assigned", false, listOf("main"), 0, 123, canSuspend = true)
    private val directory = listOf(
        ManagementDirectory.Agent("main", "Vega", null, "default"),
        ManagementDirectory.Agent("another", "Vega", null, "default"),
        ManagementDirectory.Agent("hidden", "Other", null, "default"),
    )
    private val choice = """{"role":"alternate","agentId":"another","scopes":["operator.read"]}"""
    private val example = """{"reviewId":"$id","role":"alternate","agentId":"another","scopes":["operator.read"],
        "fromRole":"member","fromAgentId":"main","otherProfiles":2,"impact":{"profileId":"p1","updatedAt":123,
        "issued":1,"deviceLinks":2,"channels":1,"reservations":2,"connections":null,
        "enrollment":{"invitations":0,"applications":0,"approvals":0,"sponsored":0},
        "configuration":{"inventories":1,"sites":1,"managedSites":0,"devices":1,"offers":0,"privateReaders":0,"diagnosticViewers":0,"setup":0,"providerBindings":0},
        "jobs":{"owned":4,"enabled":3,"unassigned":0,"incoming":0}}}"""
    private val success = """{"reviewId":"$id","profileId":"p1","role":"alternate","agentId":"another"}"""

    private inner class Link(var plan: String = example, val receipt: String = success) : AssistantOperatorSession {
        override var methods = setOf(MANAGEMENT_ASSIGNMENT)
        val requests = mutableListOf<JsonObject>()
        override suspend fun request(method: String, parameters: JsonObject): JsonObject {
            check(method in methods)
            requests.add(parameters)
            val reply = when (requests.size) {
                1 -> """{"entries":[$choice]}"""
                2 -> plan
                else -> receipt
            }
            return Json.parseToJsonElement(reply) as JsonObject
        }
    }

    @Test
    fun onlyChangesTheReviewedAssignmentOnce() = runTest {
        val link = Link()
        val form = AgentAssignment.read(link, member)
        val choice = form.choices.single()
        assertThat(runCatching { form.review(choice.copy()) }.isFailure).isTrue()
        form.review(choice)
        assertThat(form.preview?.impact?.jobs?.enabled).isEqualTo(3)
        assertThat(form.preview?.others).isEqualTo(2)
        assertThat(link.requests).hasSize(2)
        form.confirm.complete(true)
        form.apply()
        assertThat(link.requests.last()).isEqualTo(Json.parseToJsonElement(
            """{"operation":"apply","reviewId":"$id","role":"alternate","agentId":"another","acceptExistingAccess":true}"""
        ))
        assertThat(runCatching { form.apply() }.isFailure).isTrue()
        assertThat(link.requests).hasSize(3)
    }

    @Test
    fun rejectsStaleTargetsAndUncertainReceipts() = runTest {
        for (invalid in listOf("p1", "123", "main", "member", "another", "alternate", "operator.read", id)) {
            val link = Link(example.replace(invalid, "other"))
            val form = AgentAssignment.read(link, member)
            assertThat(runCatching { form.review(form.choices.single()) }.isFailure).isTrue()
            assertThat(form.preview).isNull()
        }
        for (accept in listOf(false, true)) {
            val link = Link(receipt = success.replace("p1", "p2"))
            val form = AgentAssignment.read(link, member)
            form.review(form.choices.single())
            form.confirm.complete(accept)
            repeat(2) { assertThat(runCatching { form.apply() }.isFailure).isTrue() }
            assertThat(link.requests).hasSize(if (accept) 3 else 2)
        }
    }

    @Test
    fun keepsIdsWhenAnAgentHasNoDistinctDirectoryName() = runTest {
        val link = Link()
        val entries = listOf(
            ManagementDirectory.Agent("main", null, null, "default"),
            ManagementDirectory.Agent("another", "another", null, "default"),
        )
        val form = AgentAssignment.read(link, member, entries)
        assertThat(form.directoryName("main")).isNull()
        assertThat(form.directoryName("another")).isNull()
        assertThat(form.directoryName("unknown")).isNull()
        assertThat(form.choices.single().agent).isEqualTo("another")
        assertThat(link.requests).hasSize(1)
    }

    @Test
    fun requiresAnEligibleMemberAndEffectiveMethod() = runTest {
        val link = Link()
        for (bad in listOf(member.copy(owner = true), member.copy(self = true), member.copy(suspended = true),
            member.copy(pending = true), member.copy(agents = listOf("one", "two")), member.copy(source = "default"))) {
            assertThat(runCatching { AgentAssignment.read(link, bad) }.isFailure).isTrue()
        }
        link.methods = emptySet()
        assertThat(runCatching { AgentAssignment.read(link, member) }.isFailure).isTrue()
        assertThat(link.requests).isEmpty()
    }

    @Test
    fun opensTheChoiceOnlyForTheEligiblePersonAndCancelsBeforePreview() = runAndroidComposeUiTest<ComponentActivity> {
        val link = Link()
        val form = AgentAssignment.read(link, member, directory)
        val people = listOf(member.copy(id = "p0", self = true), member, member.copy(id = "p2", suspended = true))
        var selected by androidx.compose.runtime.mutableStateOf<ManagementDirectory.Person?>(null)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (selected == null) {
                        DirectoryFields(ManagementDirectory(people, emptyList()), reviewAgent = { selected = it })
                    } else {
                        AgentAssignmentFields(form)
                    }
                }
            }
        }
        onNodeWithText("Agenten wechseln").performScrollTo().performClick()
        runOnIdle { assertThat(selected).isSameInstanceAs(member) }
        onAllNodesWithText("Vega").assertCountEquals(2)
        onNodeWithText("Other").assertDoesNotExist()
        onNodeWithText("main").performScrollTo().assertIsDisplayed()
        onNodeWithText("another").performScrollTo().assertIsDisplayed()
        onNodeWithText("Abbrechen").performScrollTo().performClick()
        assertThat(form.choose.await()).isNull()
        assertThat(link.requests).hasSize(1)
    }

    @Test
    fun showsImpactAndSharedTargetBeforeGrantingAccess() = runAndroidComposeUiTest<ComponentActivity> {
        val link = Link()
        val form = AgentAssignment.read(link, member, directory)
        form.review(form.choices.single())
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentAssignmentFields(form) }
            }
        }
        onAllNodesWithText("Vega").assertCountEquals(2)
        onNodeWithText("Other").assertDoesNotExist()
        for (label in listOf("Robin", "main", "another", "Weitere Profile mit konfiguriertem Zugriff", "Zeitaufträge werden nicht verschoben", "Das Inventar bleibt")) {
            onNodeWithText(label, substring = true).performScrollTo().assertIsDisplayed()
        }
        onNodeWithText("Gemeinsamen Zugriff erlauben und wechseln").performScrollTo().performClick()
        runOnIdle { assertThat(form.confirm.isCompleted).isTrue() }
        assertThat(link.requests).hasSize(2)
    }
}

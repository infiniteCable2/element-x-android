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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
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
class AgentRetirementTest : RobolectricTest() {
    private val agent = ManagementDirectory.Agent("work", "Test", "demo/model", "agent")
    private val plan = "025c5847-b4b2-42a8-88b9-63e30f563f34"
    private val details = """
        {"agent":{"kind":"agent","id":"work","origin":"agent","name":"Test","model":"demo/model"},
        "sole":false,"system":false,"talk":false,"roles":0,"wildcardRoles":1,
        "profiles":1,"pendingProfiles":0,"suspendedProfiles":0,"routes":0,"setup":0,
        "configuration":{"nameMatches":true,"modelMatches":true},
        "storage":{"auth":false,"sessions":false},"execution":{"policies":2,"allowlist":3,"mcpTools":1},
        "extensions":0,"inventory":{"inventories":0,"grants":0,"diagnosticViewers":0},"jobs":{"total":3,"enabled":1},"sessions":2,"operations":0,"enrollments":0}
    """.trimIndent()
    private val allowed = """{"impact":$details,"blocked":[],"planId":"$plan"}"""
    private val blocked = """{"impact":$details,"blocked":["references"]}"""
    private val done = """{"agentId":"work","planId":"$plan","outcome":"removed"}"""

    private val personalId = "personal-" + "a".repeat(32)
    private val personal = ManagementDirectory.Agent(personalId, "Sky", null, "default")

    // Gateway previews for a personal agent with the default model, with or without pairing.
    private fun offer(vararg ids: String, count: Int = ids.size): String {
        val fields = """
            {"agent":{"kind":"agent","id":"$personalId","name":"Sky","origin":"default"},
            "sole":false,"system":false,"talk":false,
            "extensions":0,"roles":$count,"wildcardRoles":0,"setup":0,
            "inventory":{"diagnosticViewers":0,"inventories":0,"grants":0},
            "profiles":0,"pendingProfiles":0,"suspendedProfiles":0,"routes":0,
            "jobs":{"total":0,"enabled":0},"sessions":0,
            "execution":{"policies":0,"allowlist":0,"mcpTools":0},
            "storage":{"auth":false,"sessions":false},
            "configuration":{"nameMatches":true,"modelMatches":true},
            "operations":0,"enrollments":0}
        """.trimIndent()
        val roles = ids.joinToString { """"$it"""" }
        return """{"impact":$fields,"blocked":[],"planId":"$plan","personalRoles":[$roles]}"""
    }

    @Test
    fun confirmsOnlyReviewedPersonalRoles() = runTest {
        for (row in listOf(offer(personalId), offer(personalId, "$personalId-read"))) {
            val link = Link(row, done.replace("work", personalId))
            val review = previewAgentRetirement(link, personal)
            assertThat(review.apply(link)).isTrue()
            assertThat(link.requests.last().toString()).isEqualTo(
                """{"operation":"apply","agentId":"$personalId","planId":"$plan","removePersonalRoles":true}""",
            )
        }
    }

    @Test
    fun rejectsMissingForeignOrInconsistentRoleLists() = runTest {
        val other = "personal-" + "b".repeat(32)
        val simple = offer(personalId)
        for (invalid in listOf(
            offer(), offer(other), offer(personalId, personalId), offer("$personalId-read"),
            offer(personalId, "$other-read"), offer(personalId, "$personalId-read", other),
            offer(personalId, count = 2), simple.replace(""","personalRoles":["$personalId"]""", ""),
            simple.replace("""[],"planId":"$plan"""", """["references"]"""),
            simple.replace("""["$personalId"]""", "null"),
        )) {
            val link = Link(invalid)
            assertThat(runCatching { previewAgentRetirement(link, personal) }.isFailure).isTrue()
            assertThat(link.requests).hasSize(1)
        }
        assertThat(runCatching { previewAgentRetirement(Link(simple.replace(personalId, "work")), agent) }.isFailure).isTrue()
    }

    @Test
    fun displaysBothRolesBeforeTypedConfirmation() = runAndroidComposeUiTest<ComponentActivity> {
        val review = previewAgentRetirement(Link(offer(personalId, "$personalId-read")), personal)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentRetirementFields(review) }
            }
        }
        val confirm = onNodeWithText("Agent und Rollen sichern und entfernen")
        confirm.performScrollTo().assertIsNotEnabled()
        onNodeWithText("$personalId-read").performScrollTo().assertExists()
        onNodeWithText("Zum Bestätigen $personalId eingeben").performScrollTo().performTextInput(personalId)
        confirm.performScrollTo().assertIsEnabled().performClick()
        assertThat(review.approve.await()).isTrue()
    }

    private class Link(vararg val responses: String) : AssistantOperatorSession {
        override val methods = setOf(MANAGEMENT_AGENT_REMOVAL)
        val requests = mutableListOf<JsonObject>()
        override suspend fun request(method: String, parameters: JsonObject): JsonObject {
            check(method == MANAGEMENT_AGENT_REMOVAL)
            requests.add(parameters)
            return Json.parseToJsonElement(responses[requests.lastIndex]) as JsonObject
        }
    }

    @Test
    fun consumesTheRemovalPlanEvenWhenTheReplyIsMissingOrInvalid() = runTest {
        for (result in listOf(done, done.replace("removed", "check"), done.replace("work", "other"), done.replace(plan, "wrong"), "")) {
            val link = Link(allowed, result)
            val review = previewAgentRetirement(link, agent)
            assertThat(runCatching { review.apply(link) }.getOrNull()).isEqualTo(when (result) {
                done -> true
                done.replace("removed", "check") -> false
                else -> null
            })
            assertThat(runCatching { review.apply(link) }.isFailure).isTrue()
            assertThat(link.requests.map { it.toString() }).containsExactly(
                """{"operation":"preview","agentId":"work"}""",
                """{"operation":"apply","agentId":"work","planId":"$plan"}""",
            ).inOrder()
        }
    }

    @Test
    fun rejectsMixedOrUnknownRemovals() = runTest {
        for (invalid in listOf(
            allowed.replace("[]", """["storage"]"""), allowed.replace("work", "other"), allowed.replace(plan, "wrong"),
            blocked.replace("references", "unknown"), blocked.replace("references", "references\",\"references"),
        )) {
            assertThat(runCatching { previewAgentRetirement(Link(invalid), agent) }.isFailure).isTrue()
        }
        val link = Link(blocked)
        val review = previewAgentRetirement(link, agent)
        assertThat(runCatching { review.apply(link) }.isFailure).isTrue()
        assertThat(link.requests).hasSize(1)
    }

    @Test
    fun requiresExactAgentIdentifierOnSmallScreens() = runAndroidComposeUiTest<ComponentActivity> {
        val review = previewAgentRetirement(Link(allowed), agent)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentRetirementFields(review) }
            }
        }
        val button = onNodeWithText("Sichern und entfernen")
        button.performScrollTo().assertIsNotEnabled()
        val field = onNodeWithText("Zum Bestätigen work eingeben")
        field.performScrollTo().performTextInput("wor")
        button.assertIsNotEnabled()
        field.performTextInput("k")
        button.performScrollTo().assertIsEnabled().performClick()
        assertThat(review.approve.await()).isTrue()
    }

    @Test
    fun hidesRemovalForBlockedAgents() = runAndroidComposeUiTest<ComponentActivity> {
        val review = previewAgentRetirement(Link(blocked), agent)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentRetirementFields(review) }
            }
        }
        onNodeWithText("Prüfe zuerst Rollen", substring = true).assertExists()
        onNodeWithText("Sichern und entfernen").assertDoesNotExist()
        onNodeWithText("Zurück").performClick()
        assertThat(review.approve.await()).isFalse()
    }
}

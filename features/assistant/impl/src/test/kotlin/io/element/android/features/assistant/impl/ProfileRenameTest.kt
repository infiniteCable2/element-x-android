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
import androidx.compose.ui.test.performTextReplacement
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
class ProfileRenameTest : RobolectricTest() {
    private val member = ManagementDirectory.Person("p1", "Robin", false, false, false, "reader", "reader", "assigned", false, listOf("main"), 0, 123)
    private val id = "550e8400-e29b-41d4-a716-446655440000"
    private val agent = ManagementDirectory.Agent("other", null, "demo/second", "agent")
    private val agentPreview = """{"planId":"$id","agentId":"other","previous":null,"displayName":"Atlas","effect":"reload"}"""
    private val agentSaved = """{"planId":"$id","outcome":"saved"}"""

    private fun agentLink(review: String = agentPreview, result: String = agentSaved) =
        Link(review, result).apply { methods = setOf(MANAGEMENT_AGENT_NAME) }

    @Test
    fun bindsAgentNameToPreviewAndAppliesOnlyOnce() = runTest {
        val link = agentLink()
        val edit = AgentRename(agent)
        edit.preview(link, "Atlas")
        assertThat(link.requests.single()).isEqualTo(Json.parseToJsonElement(
            """{"operation":"preview","agentId":"other","previous":null,"displayName":"Atlas"}""",
        ))
        edit.approve.complete(true)
        edit.apply(link)
        assertThat(link.requests.last()).isEqualTo(Json.parseToJsonElement("""{"operation":"apply","planId":"$id"}"""))
        check(runCatching { edit.apply(link) }.isFailure)
        check(runCatching { edit.preview(link, "Luna") }.isFailure)
        assertThat(link.requests).hasSize(2)
    }

    @Test
    fun refusesSubstitutedAgentMissingMethodOrUncertainReceipt() = runTest {
        for (review in listOf(
            agentPreview.replace("Atlas", "Other"),
            agentPreview.replace("other", "main"),
            agentPreview.replace("null", "\"Robin\""),
            agentPreview.replace("reload", "unknown"),
            agentPreview.replace("agentId", "profileId"),
        )) {
            check(runCatching { AgentRename(agent).preview(agentLink(review), "Atlas") }.isFailure)
        }
        check(runCatching { AgentRename(agent).preview(Link(agentPreview), "Atlas") }.isFailure)
        for (value in listOf("two  spaces", "x\nx", "a".repeat(81), "\${ENV}", "x\u202e")) check(!AgentRename(agent).valid(value))
        check(!AgentRename(agent.copy(name = "Atlas")).valid("Atlas"))
        check(!AgentRename(agent.copy(origin = "external")).valid("Atlas"))
        for (effect in listOf("restart", "live", "reload")) {
            val link = agentLink(agentPreview.replace("reload", effect), agentSaved.replace("saved", "check"))
            val edit = AgentRename(agent)
            edit.preview(link, "Atlas")
            edit.approve.complete(true)
            check(runCatching { edit.apply(link) }.isFailure)
            check(runCatching { edit.apply(link) }.isFailure)
            assertThat(link.requests).hasSize(if (effect == "restart") 1 else 2)
        }
    }

    @Test
    fun showsAgentIdentifierAndNameOnNarrowScreen() = runAndroidComposeUiTest<ComponentActivity> {
        val edit = AgentRename(agent)
        runTest { edit.preview(agentLink(), "Atlas") }
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { DirectoryRenameFields(edit, {}, {}) }
            }
        }
        for (text in listOf("Agentennamen ändern", "other", "Atlas")) {
            onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
        onNodeWithText("Namen speichern").performScrollTo().performClick()
        runOnIdle { assertThat(edit.approve.isCompleted).isTrue() }
    }

    private val preview = """{"reviewId":"$id","profileId":"p1","updatedAt":123,"previous":"Robin","displayName":"Robin Demo"}"""
    private val saved = """{"reviewId":"$id","profileId":"p1","displayName":"Robin Demo"}"""

    private class Link(vararg val responses: String) : AssistantOperatorSession {
        override var methods = setOf(MANAGEMENT_RENAME)
        val requests = mutableListOf<JsonObject>()
        override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(responses[requests.size]).also {
            check(method in methods)
            requests.add(parameters)
        }
    }

    @Test
    fun onlyCommitsTheExactReviewedOperationOnce() = runTest {
        val link = Link(preview, saved)
        val edit = ProfileRename(member)
        edit.preview(link, "Robin Demo")
        assertThat(link.requests.single()).isEqualTo(Json.parseToJsonElement(
            """{"operation":"preview","profileId":"p1","previous":"Robin","updatedAt":123,"displayName":"Robin Demo"}""",
        ))
        edit.approve.complete(true)
        edit.apply(link)
        assertThat(link.requests.last()).isEqualTo(Json.parseToJsonElement("""{"operation":"apply","reviewId":"$id"}"""))
        check(runCatching { edit.apply(link) }.isFailure)
        assertThat(link.requests).hasSize(2)
    }

    @Test
    fun neverSubmitsStaleOrReplacedNamesAndChecksTheReceipt() = runTest {
        for (invalid in listOf(
            preview.replace("""":123""", """":124"""),
            preview.replace("p1", "p2"),
            preview.replace("Robin Demo", "Replaced"),
            preview.replace("Robin", "New"),
            preview.dropLast(1) + ""","role":"other"}""",
        )) {
            val edit = ProfileRename(member)
            check(runCatching { edit.preview(Link(invalid), "Robin Demo") }.isFailure)
            assertThat(edit.proposed).isNull()
        }
        val link = Link(preview, saved.replace("p1", "p2"))
        val edit = ProfileRename(member)
        edit.preview(link, "Robin Demo")
        edit.approve.complete(true)
        check(runCatching { edit.apply(link) }.isFailure)
        check(runCatching { edit.apply(link) }.isFailure)
        assertThat(link.requests).hasSize(2)
    }

    @Test
    fun refusesPendingProfilesTechnicalOwnerInvalidInputAndUnsupportedConnections() = runTest {
        val link = Link(preview)
        val suspended = member.copy(suspended = true)
        assertThat(ProfileRename(suspended).valid("Robin Demo")).isTrue()
        for (profile in listOf(member.copy(pending = true), member.copy(owner = true), suspended.copy(archived = true))) {
            check(runCatching { ProfileRename(profile).preview(link, "Robin Demo") }.isFailure)
        }
        val edit = ProfileRename(member)
        for (invalid in listOf("", "Robin", " ", " x", "x\nname", "a\u202eb", "a".repeat(257))) {
            assertThat(edit.valid(invalid)).isFalse()
        }
        link.methods = emptySet()
        check(runCatching { edit.preview(link, "Robin Demo") }.isFailure)
        assertThat(link.requests).isEmpty()
    }

    @Test
    fun allowsNamingAPreviouslyUnnamedProfile() = runTest {
        val link = Link(preview.replace("\"Robin\"", "null"), saved)
        val edit = ProfileRename(member.copy(name = null))
        edit.preview(link, "Robin Demo")
        edit.approve.complete(true)
        edit.apply(link)
        assertThat(link.requests).hasSize(2)
    }

    @Test
    fun changesDraftBeforeAnyWriteOnASmallScreen() = runAndroidComposeUiTest<ComponentActivity> {
        val edit = ProfileRename(member)
        var draft: String? = null
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { DirectoryRenameFields(edit, {}, { draft = it }) }
            }
        }
        onNodeWithText("Neuer Name").performScrollTo().performTextReplacement("Robin Demo")
        onNodeWithText("Namen prüfen").performScrollTo().performClick()
        runOnIdle {
            assertThat(draft).isEqualTo("Robin Demo")
            assertThat(edit.approve.isCompleted).isFalse()
        }
    }

    @Test
    fun cancellationLeavesTheReviewUncommitted() = runTest {
        val link = Link(preview)
        val edit = ProfileRename(member)
        edit.preview(link, "Robin Demo")
        edit.approve.complete(false)
        check(runCatching { edit.apply(link) }.isFailure)
        assertThat(link.requests).hasSize(1)
    }

    @Test
    fun confirmsOldAndNewNameAndTheRightProfileOnSmallScreens() = runAndroidComposeUiTest<ComponentActivity> {
        val edit = ProfileRename(member)
        runTest { edit.preview(Link(preview), "Robin Demo") }
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { DirectoryRenameFields(edit, {}, {}) }
            }
        }
        for (text in listOf("p1", "Robin", "Robin Demo")) {
            onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
        onNodeWithText("Namen speichern").performScrollTo().performClick()
        runOnIdle { assertThat(edit.approve.isCompleted).isTrue() }
    }
}

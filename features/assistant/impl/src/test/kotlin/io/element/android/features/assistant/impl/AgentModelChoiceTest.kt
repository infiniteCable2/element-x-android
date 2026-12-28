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
class AgentModelChoiceTest : RobolectricTest() {
    private val agent = ManagementDirectory.Agent("main", null, "demo/first", "agent")
    private val review = "550e8400-e29b-41d4-a716-446655440000"
    private val plan = "550e8400-e29b-41d4-a716-446655440002"
    private val info = """"agentId":"main","before":"demo/first","inherited":"demo/default","fallbackCount":1"""
    private val page = """{$info,"reviewId":"$review","choices":["demo/second"],"canInherit":true}"""
    private val preview = """{$info,"planId":"$plan","value":"demo/second","effect":"reload"}"""
    private val saved = """{"planId":"$plan","outcome":"saved"}"""

    private class Link(vararg val responses: String) : AssistantOperatorSession {
        override var methods = setOf(MANAGEMENT_MODEL)
        val requests = mutableListOf<JsonObject>()
        override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(responses[requests.size]).also {
            check(method == MANAGEMENT_MODEL)
            requests.add(parameters)
        }
    }

    private class Readback(val reply: String = "") : AssistantOperatorSession {
        override var methods = setOf(MANAGEMENT_MODEL)
        override var channelAccountId = "default"
        override var operatorId = "test-operator"
        var reads = 0

        override suspend fun request(method: String, parameters: JsonObject): JsonObject {
            reads++
            check(method == MANAGEMENT_MODEL && parameters == Json.parseToJsonElement("""{"operation":"read","agentId":"main"}"""))
            return Json.parseToJsonElement(reply) as JsonObject
        }
    }

    private suspend fun pendingModel(reset: Boolean): AgentModelCheck {
        val sameDefault = info.replace("demo/default", "demo/first")
        val response = if (reset) preview.replace(""""demo/second"""", "null") else preview
        val link = Link(page.replace(info, sameDefault), response.replace(info, sameDefault))
        val edit = AgentModelChoice.read(link, agent)
        check(runCatching { AgentModelCheck(Readback(), edit) }.isFailure)
        edit.preview(link, if (reset) null else "demo/second")
        return AgentModelCheck(Readback(), edit)
    }

    @Test
    fun recheckDistinguishesTheSameModelInheritedOrPinnedAndReportsConcurrentChanges() = runTest {
        val reset = pendingModel(true)
val pinned = page.replace("demo/default", "demo/first")
        val inherited = pinned.replace(""""before":"demo/first"""", """"before":null""").replace("true", "false")
        val other = pinned.replace("demo/second", "demo/option").replace(""""before":"demo/first"""", """"before":"demo/second"""")
        assertThat(reset.read(Readback(pinned))).isEqualTo(R.string.agent_model_previous)
        assertThat(reset.read(Readback(inherited))).isEqualTo(R.string.agent_model_inherited)
        assertThat(reset.read(Readback(inherited.replace("demo/first", "demo/third")))).isEqualTo(R.string.agent_model_other)
        val choice = pendingModel(false)
        assertThat(choice.read(Readback(pinned))).isEqualTo(R.string.agent_model_previous)
        val multiple = Readback(other.dropLast(1) + ""","next":"$plan"}""")
        assertThat(choice.read(multiple)).isEqualTo(R.string.agent_model_pinned)
        assertThat(multiple.reads).isEqualTo(1)
        assertThat(choice.read(Readback(inherited.replace("demo/first", "demo/second")))).isEqualTo(R.string.agent_model_other)
        for (invalid in listOf(other.replace("main", "neighbor"), other.replace(review, "invalid"), "{}", other.replace("demo/option", "demo/second"))) {
            assertThat(runCatching { choice.read(Readback(invalid)) }.isFailure).isTrue()
        }
    }

    @Test
    fun changedOperatorAccountOrMissingModelMethodNeverSendsARead() = runTest {
        val choice = pendingModel(false)
        for (invalid in listOf(
            Readback().apply { operatorId = "other" },
            Readback().apply { channelAccountId = "other" },
            Readback().apply { methods = setOf(MANAGEMENT_DIRECTORY) },
        )) {
            assertThat(runCatching { choice.read(invalid) }.isFailure).isTrue()
            assertThat(invalid.reads).isEqualTo(0)
        }
    }

    @Test
    fun uncertainModelHasOnlyAReadButtonWhileModelAccessIsOffered() = runAndroidComposeUiTest<ComponentActivity> {
        val check = pendingModel(false)
        val methods = androidx.compose.runtime.mutableStateOf(setOf(MANAGEMENT_MODEL))
        var clicks = 0
        setContent {
            ElementTheme { ManagementRecheck(check, methods.value) { clicks++ } }
        }
        onNodeWithText("Hauptmodell erneut prüfen").performClick()
        runOnIdle {
            assertThat(clicks).isEqualTo(1)
            methods.value = setOf(MANAGEMENT_DIRECTORY)
        }
        onNodeWithText("Hauptmodell erneut prüfen").assertDoesNotExist()
        onNodeWithText("Das Hauptmodell konnte nicht geprüft werden.", substring = true).assertIsDisplayed()
    }

    @Test
    fun onlyCommitsTheExactReviewedOperationOnce() = runTest {
        val link = Link(page, preview, saved)
        val edit = AgentModelChoice.read(link, agent)
        edit.preview(link, "demo/second")
        edit.confirm.complete(true)
        edit.apply(link)
        check(runCatching { edit.apply(link) }.isFailure)
        assertThat(link.requests.map { it.toString() }).containsExactly(
            """{"operation":"read","agentId":"main"}""",
            """{"operation":"preview","reviewId":"$review","value":"demo/second"}""",
            """{"operation":"apply","planId":"$plan"}""",
        ).inOrder()
    }

    @Test
    fun inheritanceRequiresPermissionAndCancellationDoesNotWrite() = runTest {
        val link = Link(page, preview.replace(""""demo/second"""", "null"))
        val edit = AgentModelChoice.read(link, agent)
        edit.preview(link, null)
        assertThat(link.requests.last().toString()).contains(""""value":null""")
        edit.confirm.complete(false)
        check(runCatching { edit.apply(link) }.isFailure)
        assertThat(link.requests).hasSize(2)
        val restricted = Link(page.replace("true", "false"))
        val other = AgentModelChoice.read(restricted, agent)
        check(runCatching { other.preview(restricted, null) }.isFailure)
        check(runCatching { other.preview(restricted, "demo/unknown") }.isFailure)
        assertThat(restricted.requests).hasSize(1)
    }

    @Test
    fun rejectsStaleViewsChangedPlansAndUnconfirmedWrites() = runTest {
        for (invalid in listOf(page.replace("demo/first", "demo/other"), page.replace("main", "unknown"), page.replace("demo/second", "demo/second@profile"))) {
            check(runCatching { AgentModelChoice.read(Link(invalid), agent) }.isFailure)
        }
        for (invalid in listOf(preview.replace("main", "other"), preview.replace("demo/second", "demo/third"), preview.replace("Count\":1", "Count\":0"))) {
            val link = Link(page, invalid)
            val edit = AgentModelChoice.read(link, agent)
            check(runCatching { edit.preview(link, "demo/second") }.isFailure)
        }
        val link = Link(page, preview, saved.replace("saved", "check"))
        val edit = AgentModelChoice.read(link, agent)
        edit.preview(link, "demo/second")
        edit.confirm.complete(true)
        repeat(2) { check(runCatching { edit.apply(link) }.isFailure) }
        assertThat(link.requests).hasSize(3)
    }

    @Test
    fun refusesExternalRuntimeRestartAndMissingMethod() = runTest {
        val link = Link(page, preview.replace("reload", "restart"))
        check(runCatching { AgentModelChoice.read(link, agent.copy(origin = "external")) }.isFailure)
        val edit = AgentModelChoice.read(link, agent)
        edit.preview(link, "demo/second")
        edit.confirm.complete(true)
        check(runCatching { edit.apply(link) }.isFailure)
        link.methods = emptySet()
        check(runCatching { AgentModelChoice.read(link, agent) }.isFailure)
        assertThat(link.requests).hasSize(2)
    }

    @Test
    fun verifiesAllPagesBeforeOfferingTheFullSelection() = runTest {
        val part = page.dropLast(1) + ""","next":"$plan"}"""
        val last = page.replace("demo/second", "demo/third")
        val link = Link(part, last)
        assertThat(AgentModelChoice.read(link, agent).choices).containsExactly("demo/second", "demo/third").inOrder()
        for (invalid in listOf(part, page, last.replace(review, plan))) {
            check(runCatching { AgentModelChoice.read(Link(part, invalid), agent) }.isFailure)
        }
    }

    @Test
    fun showsBeforeAndAfterOnSmallScreens() = runAndroidComposeUiTest<ComponentActivity> {
        val link = Link(page, preview)
        val edit = runTestChoice(link)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentModelFields(edit) {} }
            }
        }
        for (text in listOf("demo/first", "demo/default", "demo/second")) {
            onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed()
        }
        onNodeWithText("Modellwahl speichern").performScrollTo().performClick()
        runOnIdle { assertThat(edit.confirm.isCompleted).isTrue() }
    }

    @Test
    fun filtersAcrossPagesOnSmallScreens() = runAndroidComposeUiTest<ComponentActivity> {
        val options = (1..24).joinToString(",") { """"demo/option$it"""" }
        val first = page.replace(""""demo/second"""", options).dropLast(1) + ""","next":"$plan"}"""
        lateinit var edit: AgentModelChoice
        runTest { edit = AgentModelChoice.read(Link(first, page), agent) }
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentModelFields(edit) {} }
            }
        }
        onNodeWithText("Modelle filtern").performScrollTo().performTextReplacement("SECOND")
        onNodeWithText("demo/second").performScrollTo().performClick()
        runTest { assertThat(edit.select.await()?.ref).isEqualTo("demo/second") }
    }

    private fun runTestChoice(link: Link): AgentModelChoice {
        lateinit var edit: AgentModelChoice
        runTest {
            edit = AgentModelChoice.read(link, agent)
            edit.preview(link, "demo/second")
        }
        return edit
    }
}

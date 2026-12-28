/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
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
class GatewaySettingsTest : RobolectricTest() {
    private val id = "e280449c-e525-428d-a1f3-aaaa11112222"
    private val plan = "24eee0bf-24be-42ee-9df4-111122223333"
    private val row = """{"reviewId":"$id","field":"messages.ackReactionScope","value":"direct","effective":"direct","live":null,
        "history":[{"atMs":1700000000000,"before":null,"after":"direct"}],"overrides":{"channels":2,"accounts":1},"choices":["group-mentions","group-all","direct","all","off","none"]}"""
    private val preview = """{"planId":"$plan","field":"messages.ackReactionScope","before":"direct","value":null,"effect":"reload"}"""
    private val receipt = """{"planId":"$plan","outcome":"saved"}"""

    private class Link(vararg val responses: String) : AssistantOperatorSession {
        override var methods = setOf(MANAGEMENT_SETTINGS)
        val calls = mutableListOf<JsonObject>()
        var attempted = false
        override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(responses[calls.size.also {
            check(method == MANAGEMENT_SETTINGS)
            calls.add(parameters)
        }])
    }

    private suspend fun send(link: Link, confirm: Boolean = true) = editMessageSetting(
        link,
        select = {
            assertThat(it.live).isEqualTo(MessageAudience.Default)
            assertThat(it.options).containsExactly(MessageAudience.Default, MessageAudience.Mentions, MessageAudience.Groups, MessageAudience.All, MessageAudience.Off, MessageAudience.None)
            MessageAudience.Default
        },
        review = { confirm },
        beforeWrite = { link.attempted = true },
    )

    @Test
    fun onlyAppliesTheReviewedPlanAndNeverReplaysAnUncertainWrite() = runTest {
        val link = Link(row, preview, receipt)
        assertThat(send(link)).isEqualTo(R.string.reaction_saved)
        assertThat(link.calls).containsExactly(
            Json.parseToJsonElement("""{"operation":"read","field":"messages.ackReactionScope"}"""),
            Json.parseToJsonElement("""{"operation":"preview","reviewId":"$id","field":"messages.ackReactionScope","value":null}"""),
            Json.parseToJsonElement("""{"operation":"apply","planId":"$plan"}"""),
        ).inOrder()
        val uncertain = Link(row, preview, receipt.replace("saved", "check"))
        assertThat(send(uncertain)).isEqualTo(R.string.reaction_check)
        assertThat(uncertain.calls).hasSize(3)
        val lost = Link(row, preview, receipt.replace(plan, id))
        assertThat(runCatching { send(lost) }.isFailure).isTrue()
        assertThat(lost.attempted).isTrue()
        assertThat(lost.calls).hasSize(3)
    }

    @Test
    fun missingRightsMalformedDataAndMismatchedChangesNeverWrite() = runTest {
        val denied = Link(row).apply { methods = emptySet() }
        assertThat(runCatching { send(denied) }.isFailure).isTrue()
        assertThat(denied.calls).isEmpty()
        assertThat(ManagementSection.available(setOf(MANAGEMENT_STATUS))).doesNotContain(ManagementSection.Settings)
        for (link in listOf(
            Link(row.replace("group-all", "invalid")),
            Link(row.replace("\"after\":\"direct\"", "\"after\":\"off\"")),
            Link(row.replace("\"before\":null", "\"before\":\"direct\"")),
            Link(row.replace("1700000000000", "-1")),
            Link(row.replace("\"atMs\":", "\"extra\":1,\"atMs\":")),
            Link(row.replace("\"channels\":2", "\"channels\":-2")),
            Link(row, preview.replace("null", "\"all\"")),
            Link(row, preview.replace("direct", "off")),
            Link(row, preview.replace("messages.ackReactionScope", "gateway")),
        )) {
            assertThat(runCatching { send(link) }.isFailure).isTrue()
            assertThat(link.attempted).isFalse()
        }
    }

    @Test
    fun cancellationRestartAndStaleReadDoNotApply() = runTest {
        val cancelled = Link(row, preview)
        assertThat(send(cancelled, false)).isNull()
        val blocked = Link(row, preview.replace("reload", "restart"))
        assertThat(send(blocked)).isNull()
        val stale = Link(row, """{"outcome":"reload"}""")
        assertThat(send(stale)).isEqualTo(R.string.reaction_changed)
        listOf(cancelled, blocked, stale).forEach { assertThat(it.calls).hasSize(2) }
    }

    @Test
    fun reviewingAnOlderSpellingPreservesTheExactAuthoredValue() = runTest {
        val link = Link(
            row.replace("\"before\":null", "\"before\":\"none\""),
            preview.replace("null", "\"none\""),
        )
        editMessageSetting(
            link,
            select = { it.history.single().before },
            review = {
                assertThat(it.after).isEqualTo(MessageAudience.None)
                false
            },
            beforeWrite = { error("review only") },
        )
        assertThat(link.calls).hasSize(2)
        assertThat(link.calls.last()["value"]).isEqualTo(Json.parseToJsonElement("\"none\""))
    }

    @Test
    fun historyOnlySelectsAValueForReview() = runAndroidComposeUiTest<ComponentActivity> {
        val setting = MessageSetting(
            MessageAudience.Direct, MessageAudience.Direct, MessageAudience.Default, 1, 0,
            listOf(MessageAudience.Default, MessageAudience.All),
            listOf(MessageChange(1700000000000L, MessageAudience.Default, MessageAudience.Direct)),
        )
        setContent {
            ElementTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MessageSettingFields(setting) } }
        }
        onNodeWithText("Standard → Direktnachrichten", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Vorherigen Wert prüfen").performScrollTo().performClick()
        onNodeWithText("Änderung speichern").assertDoesNotExist()
        runOnIdle { assertThat(setting.select.isCompleted).isTrue() }
    }

    @Test
    fun readsTheTwoIsolatedGatewayRestartReceiptsWithoutWriting() = runTest {
        val receipts = listOf(
            """{"reviewId":"c1fd38a8-c368-4a04-8ab8-e134afd77fb8","field":"messages.ackReactionScope","value":"direct","effective":"direct","live":"direct","overrides":{"channels":0,"accounts":0},"choices":["group-mentions","group-all","direct","all","off","none"],"history":[{"atMs":1798223501587,"before":null,"after":"direct"}]}""",
            """{"reviewId":"e5efe238-fcc8-4d11-a129-4c8ef9c55e58","field":"messages.ackReactionScope","value":null,"effective":null,"live":null,"overrides":{"channels":0,"accounts":0},"choices":["group-mentions","group-all","direct","all","off","none"],"history":[{"atMs":1798223511672,"before":"direct","after":null},{"atMs":1798223501587,"before":null,"after":"direct"}]}""",
        )
        for ((index, json) in receipts.withIndex()) {
            val link = Link(json)
            val expected = if (index == 0) MessageAudience.Direct else MessageAudience.Default
            val previous = if (index == 0) MessageAudience.Default else MessageAudience.Direct
            editMessageSetting(
                link,
                select = {
                    assertThat(it.live).isEqualTo(expected)
                    assertThat(it.value).isEqualTo(expected)
                    assertThat(it.history).hasSize(index + 1)
                    assertThat(it.history.first().before).isEqualTo(previous)
                    null
                },
                review = { error("read only") },
                beforeWrite = { error("read only") },
            )
            assertThat(link.calls).hasSize(1)
        }
    }

    @Test
    fun refusesRestartOnSmallScreen() = runAndroidComposeUiTest<ComponentActivity> {
        val review = MessageReview(MessageAudience.Direct, MessageAudience.All, ChangeEffect.Restart)
        setContent {
            ElementTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MessageSettingConfirmation(review) } }
        }
        onNodeWithText("Direktnachrichten").assertIsDisplayed()
        onNodeWithText("Alle Nachrichten").assertIsDisplayed()
        onNodeWithText("Änderung speichern").assertDoesNotExist()
        onNodeWithText("Abbrechen").performScrollTo().performClick()
        runOnIdle { assertThat(review.confirm.isCompleted).isTrue() }
    }

    private val noticeRow = """{"reviewId":"$id","field":"messages.modelFallbackNotices","value":"off","effective":"off","live":null,
        "history":[{"atMs":1700000000000,"before":"all","after":"off"}],"overrides":null,"choices":["direct","all","off"]}"""
    private val noticePreview = """{"planId":"$plan","field":"messages.modelFallbackNotices","before":"off","value":"all","effect":"live"}"""

    private suspend fun changeNotice(link: Link) = editMessageSetting(
        session = link,
        field = MessageField.Notices,
        select = {
            assertThat(it.field).isEqualTo(MessageField.Notices)
            assertThat(it.options).containsExactly(MessageAudience.Default, MessageAudience.Direct, MessageAudience.All)
            it.history.single().before
        },
        review = { it.field == MessageField.Notices && it.before == MessageAudience.Off && it.after == MessageAudience.All },
        beforeWrite = { link.attempted = true },
    )

    @Test
    fun onlyChangesTheReviewedNoticeAudience() = runTest {
        val link = Link(noticeRow, noticePreview, receipt)
        assertThat(changeNotice(link)).isEqualTo(R.string.reaction_saved)
        assertThat(link.calls).containsExactly(
            Json.parseToJsonElement("""{"operation":"read","field":"messages.modelFallbackNotices"}"""),
            Json.parseToJsonElement("""{"operation":"preview","reviewId":"$id","field":"messages.modelFallbackNotices","value":"all"}"""),
            Json.parseToJsonElement("""{"operation":"apply","planId":"$plan"}"""),
        ).inOrder()
    }

    @Test
    fun rejectsMixedSettingsAndReactionOnlyAudiences() = runTest {
        for (link in listOf(
            Link(row),
            Link(noticeRow.replace("\"live\":null", "\"live\":\"none\"")),
            Link(noticeRow.replace("\"before\":\"all\"", "\"before\":\"group-all\"")),
            Link(noticeRow.replace("\"overrides\":null", "\"overrides\":{}")),
            Link(noticeRow.replace("\"direct\"", "\"group-mentions\"")),
            Link(noticeRow, noticePreview.replace("modelFallbackNotices", "ackReactionScope")),
            Link(noticeRow, noticePreview.replace("\"off\"", "\"direct\"")),
        )) {
            assertThat(runCatching { changeNotice(link) }.isFailure).isTrue()
            assertThat(link.attempted).isFalse()
        }
    }

    @Test
    fun explainsTheWiderAudienceBeforeSaving() = runAndroidComposeUiTest<ComponentActivity> {
        val review = MessageReview(MessageAudience.Direct, MessageAudience.All, ChangeEffect.Live, MessageField.Notices)
        setContent {
            ElementTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MessageSettingConfirmation(review) } }
        }
        onNodeWithText("Direktchats").assertIsDisplayed()
        onNodeWithText("Auch Mitglieder, Gruppen und Kanäle").assertIsDisplayed()
        onNodeWithText("Modellnamen, Anbieter", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Abbrechen").performScrollTo().performClick()
        runOnIdle { assertThat(review.confirm.isCompleted).isTrue() }
    }

    @Test
    fun waitingForTheGatewayDoesNotAnnounceSuccessOrOfferAnotherWrite() = runAndroidComposeUiTest<ComponentActivity> {
        val progress = mutableStateOf(ManagementProgress.Working)
        setContent { ElementTheme { Column { ManagementProgressIndicator(progress.value) } } }
        onNodeWithText("Anfrage wird bearbeitet …").assertIsDisplayed()
        runOnIdle { progress.value = ManagementProgress.Preview }
        onNodeWithText("Änderung wird geprüft …").assertIsDisplayed()
        runOnIdle { progress.value = ManagementProgress.AwaitingReply }
        onNodeWithText("Warte auf Bestätigung vom Gateway …").assertIsDisplayed()
        onNodeWithText("Änderung wird geprüft …").assertDoesNotExist()
        onNodeWithText("Änderung speichern").assertDoesNotExist()
        onNodeWithText("Gespeichert", substring = true).assertDoesNotExist()
    }
}

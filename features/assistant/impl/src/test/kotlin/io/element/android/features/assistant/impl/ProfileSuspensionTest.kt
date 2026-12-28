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
class ProfileSuspensionTest : RobolectricTest() {
    private val id = "550e8400-e29b-41d4-a716-446655440000"
    private val member = ManagementDirectory.Person("p1", "Robin", false, false, false, "member", "member", "assigned", false, listOf("main"), 0, 123, canSuspend = true)
    private val example = """{"profileId":"p1","updatedAt":123,"suspended":true,"role":"member","agentId":"main","effect":"reload","reviewId":"$id"}"""

    private inner class Link(var preview: String = example, val outcome: String = "saved") : AssistantOperatorSession {
        override var methods = setOf(MANAGEMENT_SUSPENSION)
        val requests = mutableListOf<JsonObject>()
        override suspend fun request(method: String, parameters: JsonObject): JsonObject {
            check(method in methods)
            requests.add(parameters)
            val reply = if (requests.size == 1) preview else """{"reviewId":"$id","outcome":"$outcome"}"""
            return Json.parseToJsonElement(reply) as JsonObject
        }
    }

    private fun resumePreview(count: Int) = example.replace("true", "false").dropLast(1) + ""","issued":$count}"""

    private class Directory(
        val flags: String = "",
        override val operatorId: String = "operator",
        override val channelAccountId: String = "account",
        override val methods: Set<String> = setOf(MANAGEMENT_DIRECTORY),
    ) : AssistantOperatorSession {
        var reads = 0

        override suspend fun request(method: String, parameters: JsonObject): JsonObject {
            check(method == MANAGEMENT_DIRECTORY && parameters.isEmpty())
            reads++
            val entry = """{"kind":"person","id":"p1","updatedAt":123,"self":false,"owner":false,"pending":false,
                "assignedRole":"member","role":"member","roleSource":"assigned","agents":["main"],"more":0,"canSuspend":true$flags}"""
            return Json.parseToJsonElement("""{"entries":[$entry]}""") as JsonObject
        }
    }

    @Test
    fun rechecksTheEffectiveProfileWithoutRepeatingTheWrite() = runTest {
        val original = Directory()
        val check = ProfileSuspensionCheck(original, member.copy(suspended = true))
        for ((flags, result) in listOf(
            "" to R.string.profile_not_suspended,
            ""","suspended":true""" to R.string.profile_suspended,
            ""","suspended":true,"archived":true""" to R.string.profile_archived,
        )) {
            val current = Directory(flags)
            assertThat(check.read(current)).isEqualTo(result)
            assertThat(current.reads).isEqualTo(1)
        }
        assertThat(original.reads).isEqualTo(0)
        for (different in listOf(
            member.copy(id = "p2"),
            member.copy(updatedAt = 124),
            member.copy(role = "other", assigned = "other"),
            member.copy(agents = listOf("other")),
        )) {
            assertThat(ProfileSuspensionCheck(original, different).read(Directory())).isEqualTo(R.string.screen_member_changed)
        }
        assertThat(runCatching { check.read(Directory(""","archived":true""")) }.isFailure).isTrue()
    }

    @Test
    fun refusesOtherAccountsOperatorsAndMissingReadRightsBeforeQuerying() = runTest {
        val pending = ProfileSuspensionCheck(Directory(), member)
        for (other in listOf(
            Directory(operatorId = "different"),
            Directory(channelAccountId = "other"),
            Directory(methods = setOf(MANAGEMENT_SUSPENSION)),
        )) {
            assertThat(runCatching { pending.read(other) }.isFailure).isTrue()
            assertThat(other.reads).isEqualTo(0)
        }
    }

    @Test
    fun suspensionRecheckNeedsTheReadMethodOnASmallScreen() = runAndroidComposeUiTest<ComponentActivity> {
        val pending = ProfileSuspensionCheck(Directory(), member)
        val methods = androidx.compose.runtime.mutableStateOf(setOf(MANAGEMENT_SUSPENSION))
        var clicks = 0
        setContent {
            ElementTheme {
                ManagementRecheck(pending, methods.value) { clicks++ }
            }
        }
        onNodeWithText("Sperrstatus erneut prüfen").assertDoesNotExist()
        onNodeWithText("Der Profilstatus", substring = true).assertIsDisplayed()
        runOnIdle { methods.value = setOf(MANAGEMENT_DIRECTORY) }
        onNodeWithText("Sperrstatus erneut prüfen").assertIsDisplayed().performClick()
        runOnIdle { assertThat(clicks).isEqualTo(1) }
    }

    @Test
    fun requiresAnExactCredentialCountOnlyForRestoringAccess() = runTest {
        val person = member.copy(suspended = true)
        val withoutCount = example.replace("true", "false")
        for (invalid in listOf(
            withoutCount,
            resumePreview(-1),
            withoutCount.dropLast(1) + ""","issued":"1"}""",
            resumePreview(1).dropLast(1) + ""","grants":[]}""",
        )) {
            val review = ProfileSuspension(person)
            assertThat(runCatching { review.preview(Link(invalid)) }.isFailure).isTrue()
            assertThat(review.issued).isNull()
        }
        val clean = ProfileSuspension(person)
        clean.preview(Link(resumePreview(0)))
        assertThat(clean.issued).isEqualTo(0)
        val extra = Link(resumePreview(0).replace("false", "true"))
        assertThat(runCatching { ProfileSuspension(member).preview(extra) }.isFailure).isTrue()
    }

    @Test
    fun onlyChangesTheReviewedPersonOnceAndDistinguishesUncertainResults() = runTest {
        for (blocked in listOf(false, true)) {
            val link = Link(if (blocked) resumePreview(2) else example, if (blocked) "check" else "saved")
            val review = ProfileSuspension(member.copy(suspended = blocked))
            review.preview(link)
            assertThat(link.requests.single().toString()).isEqualTo("""{"operation":"preview","profileId":"p1","updatedAt":123,"suspended":${!blocked}}""")
            review.approve.complete(true)
            assertThat(review.apply(link)).isEqualTo(!blocked)
            assertThat(link.requests.last().toString()).isEqualTo("""{"operation":"apply","reviewId":"$id"}""")
            assertThat(runCatching { review.apply(link) }.isFailure).isTrue()
            assertThat(link.requests).hasSize(2)
        }
    }

    @Test
    fun rejectsWrongSubjectChangedRightsOrIneligiblePeople() = runTest {
        for (bad in listOf("p1", "123", "true", "member", "main", "reload", id)) {
            val link = Link(example.replace(bad, if (bad == "true") "false" else "42"))
            assertThat(runCatching { ProfileSuspension(member).preview(link) }.isFailure).isTrue()
        }
        for (bad in listOf(member.copy(owner = true), member.copy(self = true), member.copy(pending = true),
            member.copy(canSuspend = false), member.copy(source = "default"), member.copy(agents = listOf("one", "two")))) {
            val link = Link()
            assertThat(runCatching { ProfileSuspension(bad).preview(link) }.isFailure).isTrue()
            assertThat(link.requests).isEmpty()
        }
    }

    @Test
    fun neverAppliesAfterCancellationConnectionChangeOrRightsLoss() = runTest {
        for (case in 1..3) {
            val link = Link()
            val review = ProfileSuspension(member)
            review.preview(link)
            review.approve.complete(case != 1)
            if (case == 2) link.methods = emptySet()
            val next = if (case == 3) Link() else link
            assertThat(runCatching { review.apply(next) }.isFailure).isTrue()
            assertThat(link.requests).hasSize(1)
            if (next !== link) assertThat(next.requests).isEmpty()
        }
    }

    private val impactJson = """{"profileId":"p1","updatedAt":123,"channels":1,"reservations":1,"deviceLinks":1,"issued":0,"connections":0,"enrollment":{"invitations":0,"applications":0,"approvals":0,"sponsored":0},"jobs":null,"configuration":null}"""
    private fun archivePreview(archive: Boolean) = example.dropLast(1) + ""","archived":$archive,"otherProfiles":2,"impact":$impactJson}"""

    @Test
    fun archiveRoundTripNeverUnsuspendsAndNeverAppliesTwice() = runTest {
        for (archive in listOf(true, false)) {
            val person = member.copy(suspended = true, archived = !archive)
            val review = ProfileSuspension(person, changeArchive = true)
            val link = Link(archivePreview(archive))
            review.preview(link)
            assertThat(link.requests.single().toString()).isEqualTo("""{"operation":"preview","profileId":"p1","updatedAt":123,"suspended":true,"archived":$archive}""")
            assertThat(review.otherProfiles).isEqualTo(2)
            assertThat(review.impact?.person).isEqualTo(person)
            review.approve.complete(true)
            assertThat(review.apply(link)).isTrue()
            assertThat(runCatching { review.apply(link) }.isFailure).isTrue()
            assertThat(link.requests).hasSize(2)
        }
    }

    @Test
    fun refusesStaleArchiveDataAndDirectReactivation() = runTest {
        val person = member.copy(suspended = true)
        val good = archivePreview(true)
        for (bad in listOf(
            good.replace("issued\":0", "issued\":1"),
            good.replace("connections\":0", "connections\":null"),
            good.replace("applications\":0", "applications\":1"),
            good.replace("otherProfiles\":2", "otherProfiles\":-1"),
            good.replace("archived\":true", "archived\":false"),
            good.replace(impactJson, impactJson.replace("p1", "other")),
            example,
        )) {
            assertThat(runCatching { ProfileSuspension(person, true).preview(Link(bad)) }.isFailure).isTrue()
        }
        val link = Link()
        assertThat(runCatching { ProfileSuspension(person.copy(archived = true)).preview(link) }.isFailure).isTrue()
        assertThat(runCatching { ProfileSuspension(member, true).preview(link) }.isFailure).isTrue()
        assertThat(link.requests).isEmpty()
    }

    @Test
    fun keepsArchivedPeopleSeparateAndOffersOnlySuspendedRestoration() = runAndroidComposeUiTest<ComponentActivity> {
        val archived = member.copy(suspended = true, archived = true)
        val data = parseProfileImpact(Json.parseToJsonElement(impactJson) as JsonObject, archived)
        val snapshot = ManagementDirectory(listOf(archived, member.copy(id = "p2", name = "Alex")), emptyList())
        val expanded = androidx.compose.runtime.mutableStateOf(false)
        var picked: ManagementDirectory.Person? = null
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DirectoryFields(
                        snapshot,
                        inspect = { expanded.value = true },
                        impact = if (expanded.value) data else null,
                        reviewAccess = { error("No direct activation") },
                        reviewArchive = { picked = it },
                    )
                }
            }
        }
        onNodeWithText("Robin").assertDoesNotExist()
        onNodeWithText("Personen (1)").assertIsDisplayed()
        onNodeWithText("Archivierte Profile anzeigen (1)").performScrollTo().performClick()
        onNodeWithText("Robin").performScrollTo().assertIsDisplayed()
        onNodeWithText("Archiviert · OpenClaw-Zugang gesperrt").performScrollTo().assertIsDisplayed()
        runOnIdle { expanded.value = true }
        onNodeWithText("Freigabe prüfen").assertDoesNotExist()
        onNodeWithText("Wiederherstellung prüfen").performScrollTo().performClick()
        runOnIdle { assertThat(picked).isEqualTo(archived) }
    }

    @Test
    fun warnsOnlyForOutstandingCredentialsOnASuspendedProfile() = runAndroidComposeUiTest<ComponentActivity> {
        val blocked = member.copy(suspended = true)
        val current = parseProfileImpact(Json.parseToJsonElement(impactJson) as JsonObject, blocked)
        val model = androidx.compose.runtime.mutableStateOf(current)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ProfileImpactFields(model.value) }
            }
        }
        val warning = onNodeWithText("Trotz Sperre", substring = true)
        warning.assertDoesNotExist()
        runOnIdle { model.value = current.copy(issued = 1) }
        warning.performScrollTo().assertIsDisplayed()
        runOnIdle { model.value = current.copy(person = member, issued = 1) }
        warning.assertDoesNotExist()
    }

    @Test
    fun archivedDevicesCanBeReviewedWithoutRestoringTheProfile() = runAndroidComposeUiTest<ComponentActivity> {
        val person = member.copy(suspended = true, archived = true)
        val snapshot = ManagementDirectory(listOf(person), emptyList())
        val data = parseProfileImpact(Json.parseToJsonElement(impactJson) as JsonObject, person)
        val current = androidx.compose.runtime.mutableStateOf(data.copy(issued = 1))
        var selected: ManagementDirectory.Person? = null
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DirectoryFields(
                        snapshot,
                        inspect = {},
                        impact = current.value,
                        reviewLogins = { selected = it },
                        reviewAccess = { error("Do not reactivate") },
                        reviewArchive = { error("Do not restore") },
                    )
                }
            }
        }
        onNodeWithText("Archivierte Profile ausblenden (1)").performScrollTo().assertIsDisplayed()
        onNodeWithText("Trotz Sperre", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Freigabe prüfen").assertDoesNotExist()
        onNodeWithText("Gerätezugänge prüfen").performScrollTo().performClick()
        runOnIdle {
            assertThat(selected).isEqualTo(person)
            current.value = data
        }
        onNodeWithText("Trotz Sperre", substring = true).assertDoesNotExist()
        onNodeWithText("Gerätezugänge prüfen").assertDoesNotExist()
        onNodeWithText("Archiviert · OpenClaw-Zugang gesperrt").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun unarchivePreviewAlsoWarnsAboutOldCredentials() = runAndroidComposeUiTest<ComponentActivity> {
        val review = ProfileSuspension(member.copy(suspended = true, archived = true), changeArchive = true)
        review.preview(Link(archivePreview(false).replace(""""issued":0""", """"issued":1""")))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ProfileSuspensionFields(review) }
            }
        }
        onNodeWithText("Trotz Sperre", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("OpenClaw-Zugang freigeben").assertDoesNotExist()
        onNodeWithText("Gesperrt wiederherstellen").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun archivedProfileConfirmationShowsSharedAgentAndDoesNotEnableAccess() = runAndroidComposeUiTest<ComponentActivity> {
        val review = ProfileSuspension(member.copy(suspended = true, archived = true), changeArchive = true)
        review.preview(Link(archivePreview(false)))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ProfileSuspensionFields(review) }
            }
        }
        onNodeWithText("Weitere Profile mit Zugriff", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("bleibt gesperrt", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("OpenClaw-Zugang freigeben").assertDoesNotExist()
        onNodeWithText("Gesperrt wiederherstellen").performScrollTo().performClick()
        runOnIdle { assertThat(review.approve.isCompleted).isTrue() }
    }

    @Test
    fun confirmsRestoreOnNarrowScreenWithCurrentRoleAndAgent() = runAndroidComposeUiTest<ComponentActivity> {
        val review = ProfileSuspension(member.copy(suspended = true))
        review.preview(Link(resumePreview(2)))
        assertThat(review.issued).isEqualTo(2)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ProfileSuspensionFields(review) }
            }
        }
        onNodeWithText("Robin").assertIsDisplayed()
        onNodeWithText("member", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("main", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Gültige Gerätenachweise").performScrollTo().assertIsDisplayed()
        onNodeWithText("2").performScrollTo().assertIsDisplayed()
        onNodeWithText("Verlorene Geräte", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("OpenClaw-Zugang freigeben").performScrollTo().performClick()
        runOnIdle { assertThat(review.approve.isCompleted).isTrue() }
    }
}

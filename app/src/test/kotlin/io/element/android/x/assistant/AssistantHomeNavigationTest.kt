// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package io.element.android.x.assistant

import android.app.Application
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.JobStatus
import io.element.android.features.assistant.api.PersonalJob
import io.element.android.features.assistant.api.WorkSource
import io.element.android.features.assistant.api.WorkView
import io.element.android.features.assistant.impl.WorkRoom
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.test.room.aRoomSummary
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.tests.testutils.setSafeContent
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(application = Application::class, qualifiers = "de-w412dp-h1080dp")
class AssistantHomeNavigationTest : RobolectricTest() {
    private val nova = RoomId("!main:example.org")
    private val second = RoomId("!second:example.org")

    @Test
    fun primaryAboveRequestsAndWorkRegardlessOfRecency() = runAndroidComposeUiTest {
        val chat = aRoomSummary(nova, "Nova")
        val more = aRoomSummary(second, "Reise")
        val jobs = listOf(JobStatus.NEEDS_INPUT, JobStatus.RUNNING, JobStatus.RUNNING, JobStatus.WAITING).mapIndexed { i, status ->
            PersonalJob("job$i", WorkSource.MATRIX, status, title = "Job$i", updated = 10L - i)
        }
        val work = listOf(WorkRoom(nova, "Nova", WorkView(available = true, fresh = true, jobs = jobs)))
        var selected = ""
        val busy = mutableStateOf(false)
        setSafeContent {
            ElementTheme {
                AssistantHomeList(
                    rememberLazyListState(), listOf(more, chat), nova, true, false, false, false,
                    if (busy.value) work else emptyList(), busy.value, { Text("Anfrage") },
                    {}, {}, { _, _ -> selected = "work" }, { selected = "devices" }, { selected = "settings" },
                ) { room, main -> Text(if (main) "Hauptchat " + room.info.name else room.info.name.orEmpty()) }
            }
        }
        onNodeWithText("Hauptchat Nova").assertIsDisplayed()
        runOnIdle { busy.value = true }
        val order = listOf("Hauptchat Nova", "Anfrage", "Job1", "Job2", "Alle Aufträge", "Reise", "Meine Geräte", "Einstellungen")
        val tops = order.map { name ->
            onAllNodesWithText(name).assertCountEquals(1)
            onNodeWithText(name).fetchSemanticsNode().boundsInRoot.top
        }
        assertThat(tops).isInStrictOrder()
        onNodeWithText("Job0").assertDoesNotExist()
        onNodeWithText("Job3").assertDoesNotExist()
        onNodeWithText("Alle Aufträge").performClick()
        runOnIdle { assertThat(selected).isEqualTo("work") }
        onNodeWithText("Meine Geräte").performClick()
        runOnIdle { assertThat(selected).isEqualTo("devices") }
        onNodeWithText("Einstellungen").performClick()
        runOnIdle { assertThat(selected).isEqualTo("settings") }
    }

    @Test
    fun identityMismatchOffersReviewAndNoInventory() = runAndroidComposeUiTest {
        val chat = aRoomSummary(nova, "Nova")
        var reviewed = false
        setSafeContent {
            ElementTheme {
                AssistantHomeList(
                    rememberLazyListState(), listOf(chat), nova, true, false, true, true, emptyList(), true,
                    { Text("Anfrage") }, {}, { reviewed = true }, { _, _ -> }, {}, {},
                ) { _, _ -> Text("Nova") }
            }
        }
        onNodeWithText("Meine Geräte").assertDoesNotExist()
        onNodeWithText("Anfrage").assertDoesNotExist()
        onNodeWithText("Hauptassistenz prüfen").performClick()
        runOnIdle { assertThat(reviewed).isTrue() }
    }

    @Test
    fun groupedPreferencesContainOnlyOneLocationEntry() = runAndroidComposeUiTest {
        val management = mutableStateOf(false)
        setSafeContent {
            ElementTheme { AssistantPreferencesContent(UserId("@me:example.org"), management.value) {} }
        }
        listOf("Auf diesem Telefon", "Sprache und Assistenzpunkt", "Standorte und Räume", "Meine Gateway-Verbindung", "Einladung einlösen", "Anfragen und Verlauf").forEach {
            onAllNodesWithText(it).assertCountEquals(1)
        }
        onNodeWithText("Verwaltung").assertDoesNotExist()
        onNodeWithText("Verwaltungsschlüssel").assertDoesNotExist()
        runOnIdle { management.value = true }
        onNodeWithText("Verwaltung").assertDoesNotExist()
        onAllNodesWithText("Meine Gateway-Verbindung").assertCountEquals(1)
        onNodeWithText("Verwaltungsschlüssel").performScrollTo().performClick()
        runOnIdle {
            val intent = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
            assertThat(intent.getStringExtra("account")).isEqualTo("@me:example.org")
            assertThat(intent.getBooleanExtra("management", false)).isTrue()
            assertThat(intent.getStringExtra("section")).isEqualTo("Key")
            management.value = false
        }
        onNodeWithText("Verwaltungsschlüssel").assertDoesNotExist()
        onNodeWithText("Verwaltung").assertDoesNotExist()
    }
}

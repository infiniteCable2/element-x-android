// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package io.element.android.features.messages.impl.timeline.activity

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.element.android.features.assistant.api.JobStatus
import io.element.android.features.assistant.api.PersonalJob
import io.element.android.features.assistant.api.PersonalWork
import io.element.android.features.assistant.api.WorkSource
import io.element.android.features.assistant.api.WorkView
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.timeline.Timeline
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantProgressRoute
import io.element.android.libraries.preferences.api.store.ProgressEnvelope
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.robolectric.annotation.Config

class WorkStripTest : RobolectricTest() {
    @Test
    @Config(qualifiers = "de")
    fun opensBeforeInventoryRestoresWithoutAnchorAndClearsOnRevocation() = runAndroidComposeUiTest<androidx.activity.ComponentActivity> {
        val chat = AssistantChat(SessionId("@me:example.org"), RoomId("!room:example.org"))
        val source = object : AssistantProgressRoute(chat, MutableSharedFlow<ProgressEnvelope>()), PersonalWork {
            override val work = MutableStateFlow(WorkView())
        }
        val routes = MutableStateFlow<AssistantProgressRoute?>(source)
        val job = PersonalJob("a".repeat(32), WorkSource.MATRIX, JobStatus.WAITING, event = "\$test", title = "Synthetic job")
        setContent {
            val activity = rememberChatActivity(routes, Timeline.Mode.Live)
            CompositionLocalProvider(
                LocalChatActivity provides activity,
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.6f),
            ) {
                Column(Modifier.width(310.dp)) {
                    CurrentWorkStrip()
                    Text("Composer")
                }
            }
        }
        onNodeWithText("Composer").assertIsDisplayed()
        onNodeWithText("Synthetic job", substring = true).assertDoesNotExist()
        runOnIdle { source.work.value = WorkView(true, true, true, listOf(job)) }
        onNodeWithText("Synthetic job", substring = true).assertIsDisplayed().assertHasClickAction()
        onNodeWithText("Composer").assertIsDisplayed()
        val other = job.copy(id = "b".repeat(32), event = "\$other", status = JobStatus.RUNNING)
        runOnIdle { source.work.value = WorkView(true, true, true, listOf(job, other)) }
        onNodeWithText("2 aktive Aufträge · 1 wartet").assertIsDisplayed()
        runOnIdle { source.work.value = WorkView(true, true, true, listOf(job, other.copy(status = JobStatus.WAITING))) }
        onNodeWithText("2 aktive Aufträge · 2 warten").assertIsDisplayed()
        runOnIdle { source.work.value = WorkView(true, true, true, listOf(job)) }
        onNodeWithText("Synthetic job", substring = true).assertIsDisplayed()
        runOnIdle { routes.value = null }
        onNodeWithText("Synthetic job", substring = true).assertDoesNotExist()
        onNodeWithText("Composer").assertIsDisplayed()
    }
}

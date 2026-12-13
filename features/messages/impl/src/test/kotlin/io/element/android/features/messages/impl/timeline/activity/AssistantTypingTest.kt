// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
@file:OptIn(ExperimentalTestApi::class)

package io.element.android.features.messages.impl.timeline.activity

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import io.element.android.features.messages.impl.timeline.aTimelineRoomInfo
import io.element.android.features.messages.impl.timeline.components.TimelineItemVirtualRow
import io.element.android.features.messages.impl.timeline.model.TimelineItem
import io.element.android.features.messages.impl.timeline.model.virtual.TimelineItemTypingNotificationModel
import io.element.android.features.messages.impl.typing.aTypingNotificationState
import io.element.android.features.messages.impl.typing.aTypingRoomMember
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UniqueId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantProgressRoute
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.tests.testutils.setSafeContent
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Test

class AssistantTypingTest : RobolectricTest() {
    @Test
    fun `typing is hidden before the first snapshot and restored when the assistant is disabled`() = runAndroidComposeUiTest<ComponentActivity> {
        val chat = AssistantChat(
            UserId("@me:example.org"),
            RoomId("!dm:example.org"),
            confirmedAssistantUserId = "@nova:example.org",
            confirmedAssistantDeviceId = "TEST",
        )
        val route = AssistantProgressRoute(chat, emptyFlow())
        val enabled = mutableStateOf(true)
        val info = aTimelineRoomInfo(
            isDm = true,
            typingNotificationState = aTypingNotificationState(listOf(aTypingRoomMember("Nova")), reserveSpace = true),
        )
        val item = TimelineItem.Virtual(id = UniqueId("typing"), model = TimelineItemTypingNotificationModel)
        setSafeContent {
            val scope = rememberCoroutineScope()
            val activity = remember { ChatActivity(route, null, scope) }
            CompositionLocalProvider(LocalChatActivity provides activity.takeIf { enabled.value }) {
                TimelineItemVirtualRow(item, info, eventSink = {})
            }
        }
        onNodeWithText("Nova", substring = true).assertDoesNotExist()
        runOnIdle { enabled.value = false }
        onNodeWithText("Nova", substring = true).assertExists()
        runOnIdle { enabled.value = true }
        onNodeWithText("Nova", substring = true).assertDoesNotExist()
    }
}

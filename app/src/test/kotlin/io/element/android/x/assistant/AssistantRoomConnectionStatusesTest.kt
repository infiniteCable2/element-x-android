/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.callnative.impl.TalkActivity
import io.element.android.features.home.api.RoomConnectionStatus
import io.element.android.features.home.api.RoomConnectionStatus.Connection
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantRoomConnectionStatusesTest {
    @Test
    fun `room badges follow the current account Node readiness and voice attempt independently`() = runTest {
        val account = SessionId("@owner:example.org")
        val otherAccount = SessionId("@other:example.org")
        val room = RoomId("!selected:example.org")
        val otherRoom = RoomId("!other:example.org")
        val nodeChat = MutableStateFlow<AssistantChat?>(AssistantChat(account, room, networkNodeEnabled = true))
        val voiceChat = MutableStateFlow<AssistantChat?>(
            AssistantChat(account, room, voiceEnabled = true, confirmedAssistantUserId = "@assistant:example.org", confirmedAssistantDeviceId = "PEER"),
        )
        val node = MutableStateFlow(AssistantToolboxStatus(pairing = AssistantToolboxStatus.Pairing.Saved))
        val attempt = MutableStateFlow<String?>(null)
        val frame = MutableStateFlow(AssistantVoiceOverlayState.Presentation())
        val provider = AssistantRoomConnectionStatuses(
            prefs = mockk<AppPreferencesStore> {
                every { getAssistantChatFlow() } returns nodeChat
                every { getAndroidAssistantChatFlow() } returns voiceChat
            },
            nodes = mockk<AssistantNodeCoordinator> {
                every { observeStatus(account, room) } returns node
            },
            voice = mockk<AssistantVoiceController> {
                every { activeAttempt } returns attempt
                every { presentation } returns frame
            },
        )
        var statuses = emptyMap<RoomId, RoomConnectionStatus>()
        backgroundScope.launch { provider.observe(account).collect { statuses = it } }

        runCurrent()
        assertThat(statuses).containsExactly(room, RoomConnectionStatus(node = Connection.Disconnected, assistant = Connection.Confirmed))

        node.value = node.value.copy(connection = AssistantToolboxStatus.Connection.Connected)
        runCurrent()
        assertThat(statuses).containsExactly(room, RoomConnectionStatus(node = Connection.Connected, assistant = Connection.Confirmed))

        attempt.value = "attempt"
        frame.value = AssistantVoiceOverlayState.Presentation(
            attemptId = "attempt",
            sessionId = account,
            roomId = room,
            confirmedAssistantUserId = "@assistant:example.org",
            confirmedAssistantDeviceId = "PEER",
            voice = AssistantVoiceState(
                phase = AssistantVoicePhase.Muted,
                activity = TalkActivity(
                    TalkActivity.Connection.READY,
                    TalkActivity.Input(TalkActivity.InputPhase.TRANSCRIBING, true, 1, "capture", null),
                    TalkActivity.Work(2, 1, 1),
                    TalkActivity.Output(1, TalkActivity.OutputState.SUBMITTED, TalkActivity.OutputPurpose.SPEECH),
                ),
            ),
        )
        runCurrent()
        assertThat(statuses).containsExactly(room, RoomConnectionStatus(node = Connection.Connected, assistant = Connection.Connected))
        val readyVoice = frame.value.voice

        frame.value = frame.value.copy(voice = AssistantVoiceState(AssistantVoicePhase.Failed))
        attempt.value = null
        runCurrent()
        assertThat(statuses).containsExactly(room, RoomConnectionStatus(node = Connection.Connected, assistant = Connection.Disconnected))

        frame.value = frame.value.copy(voice = AssistantVoiceState(AssistantVoicePhase.Ended))
        runCurrent()
        assertThat(statuses).containsExactly(room, RoomConnectionStatus(node = Connection.Connected, assistant = Connection.Confirmed))

        attempt.value = "new-attempt"
        frame.value = frame.value.copy(attemptId = "new-attempt", voice = AssistantVoiceState(AssistantVoicePhase.Connecting))
        runCurrent()
        assertThat(statuses).containsExactly(room, RoomConnectionStatus(node = Connection.Connected, assistant = Connection.Connecting))

        voiceChat.value = voiceChat.value?.copy(confirmedAssistantDeviceId = "REPLACEMENT")
        runCurrent()
        assertThat(statuses).containsExactly(room, RoomConnectionStatus(node = Connection.Connected, assistant = Connection.Confirmed))
        frame.value = frame.value.copy(confirmedAssistantDeviceId = "REPLACEMENT", voice = readyVoice)
        runCurrent()
        assertThat(statuses).containsExactly(room, RoomConnectionStatus(node = Connection.Connected, assistant = Connection.Connected))

        node.value = node.value.copy(connection = AssistantToolboxStatus.Connection.Idle)
        runCurrent()
        assertThat(statuses).containsExactly(room, RoomConnectionStatus(node = Connection.Disconnected, assistant = Connection.Connected))

        voiceChat.value = voiceChat.value?.copy(roomId = otherRoom)
        runCurrent()
        assertThat(statuses).containsExactly(
            room, RoomConnectionStatus(node = Connection.Disconnected),
            otherRoom, RoomConnectionStatus(assistant = Connection.Confirmed),
        )

        nodeChat.value = nodeChat.value?.copy(networkNodeEnabled = false, toolboxEnabled = true)
        runCurrent()
        assertThat(statuses).containsExactly(otherRoom, RoomConnectionStatus(assistant = Connection.Confirmed))

        nodeChat.value = nodeChat.value?.copy(sessionId = otherAccount)
        voiceChat.value = voiceChat.value?.copy(sessionId = otherAccount)
        runCurrent()
        assertThat(statuses).isEmpty()
    }
}

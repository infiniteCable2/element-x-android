// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import android.app.Application
import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.test.FakeMatrixClient
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.test.FakePreferenceDataStoreFactory
import io.element.android.libraries.sessionstorage.test.observer.FakeSessionObserver
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.robolectric.annotation.Config

@Config(application = Application::class)
class AssistantDirectoryTest : RobolectricTest() {
    private val chat = AssistantChat(
        SessionId("@me:example.org"),
        RoomId("!dm:example.org"),
        confirmedAssistantUserId = "@gateway:example.org",
        confirmedAssistantDeviceId = "DEVICE"
    )
    private val first = ConfirmedAgent(chat, "first")
    private val second = ConfirmedAgent(chat.copy(roomId = RoomId("!other:example.org")), "second")

    @Test
    fun `one authenticated room per agent and gateway`() {
        assertThat(AssistantDirectory.conflicts(first, first)).isFalse()
        assertThat(AssistantDirectory.conflicts(first, second)).isFalse()
        assertThat(AssistantDirectory.conflicts(first, second.copy(agentId = "first"))).isTrue()
        assertThat(AssistantDirectory.conflicts(first, second.copy(agentId = null))).isTrue()
    }

    @Test
    fun `changing an existing room binding requires an explicit decision`() {
        assertThat(AssistantDirectory.conflicts(first, first.copy(agentId = "second"))).isTrue()
        assertThat(AssistantDirectory.conflicts(first, first.copy(chat = chat.copy(confirmedAssistantDeviceId = "OTHER")))).isTrue()
        assertThat(AssistantDirectory.conflicts(first, first.copy(agentId = null))).isFalse()
    }

    @Test
    fun `account directory and operator stay independent across replacement and logout`() = runTest {
        val sessions = FakeSessionObserver()
        val directory = AssistantDirectory(FakePreferenceDataStoreFactory(), sessions, io.element.android.libraries.preferences.test.InMemoryAppPreferencesStore())
        assertThat(directory.register(first)).isTrue()
        directory.selectMain(first)
        assertThat(directory.register(second)).isTrue()
        val replacement = second.copy(agentId = first.agentId)
        assertThat(directory.register(replacement)).isFalse()
        assertThat(directory.register(replacement, setOf(first))).isFalse()
        assertThat(directory.register(replacement, setOf(first, second))).isTrue()
        assertThat(directory.agents(chat.sessionId).first()).containsExactly(replacement)
        assertThat(directory.operator(chat.sessionId).first()).isEqualTo(first.chat)
        val other = SessionId("@other:example.org")
        assertThat(directory.register(first.copy(chat = chat.copy(sessionId = other)))).isTrue()
        sessions.onSessionDeleted(chat.sessionId.value, false)
        assertThat(directory.operator(chat.sessionId).first()).isNull()
        assertThat(directory.agents(chat.sessionId).first()).isEmpty()
        assertThat(directory.navigation(chat.sessionId).first().main).isNull()
        assertThat(directory.agents(other).first()).hasSize(1)
    }

    @Test
    fun `adding another chat preserves the migrated primary and hiding the tab preserves both chats`() = runTest {
        val prefs = io.element.android.libraries.preferences.test.InMemoryAppPreferencesStore()
        val directory = AssistantDirectory(FakePreferenceDataStoreFactory(), FakeSessionObserver(), prefs)
        val account = chat.sessionId
        assertThat(directory.navigation(account).first().visible).isFalse()
        directory.register(first)
        directory.register(second)
        directory.setVisible(account, false)
        val hidden = directory.navigation(account).first()
        assertThat(hidden.visible).isFalse()
        assertThat(hidden.main).isEqualTo(first.chat)
        assertThat(hidden.chats.keys).containsExactly(first.chat.roomId, second.chat.roomId)
        directory.setVisible(account, true)
        val dm = io.element.android.libraries.matrix.test.room.aRoomSummary(
            roomId = chat.roomId, isDirect = true, isEncrypted = true, joinedMembersCount = 2L,
        )
        assertThat(hidden.contains(dm)).isFalse()
        assertThat(directory.navigation(account).first().contains(dm)).isTrue()
        assertThat(directory.navigation(account).first().contains(dm.copy(info = dm.info.copy(isDirect = false)))).isFalse()
    }

    @Test
    fun `switch moves the personal target and drops the former phone and speech grants`() = runTest {
        val prefs = io.element.android.libraries.preferences.test.InMemoryAppPreferencesStore()
        val directory = AssistantDirectory(FakePreferenceDataStoreFactory(), FakeSessionObserver(), prefs)
        directory.register(first)
        directory.selectMain(first)
        prefs.setAssistantChatEnabled(first.chat, true)
        prefs.setAndroidAssistantDirectVoice(first.chat, true)
        directory.register(second)
        directory.selectMain(second)
        assertThat(directory.navigation(chat.sessionId).first().main).isEqualTo(second.chat)
        assertThat(directory.operator(chat.sessionId).first()).isEqualTo(second.chat)
        assertThat(prefs.getAssistantChatFlow().first()).isNull()
        assertThat(prefs.getAndroidAssistantChatFlow().first()?.voiceEnabled).isFalse()
    }

    @Test
    fun `discovery hints do not authorize a different room or nonce`() {
        val response = """{"v":1,"kind":"response","room_id":"!dm:example.org","request_id":"n","assistant":true,"agent_id":"first"}"""
        assertThat(AssistantCapabilityEvent.isResponse(response, chat.roomId, "n")).isTrue()
        assertThat(AssistantCapabilityEvent.isResponse(response, second.chat.roomId, "n")).isFalse()
        assertThat(AssistantCapabilityEvent.isResponse(response, chat.roomId, "other")).isFalse()
        assertThat(AssistantCapabilityEvent.agentId(response)).isEqualTo("first")
        assertThat(AssistantCapabilityEvent.supportsOrderedInput(response)).isFalse()
        val capable = response.trimEnd().dropLast(1) + ""","ordered_input_v1":true}"""
        assertThat(AssistantCapabilityEvent.supportsOrderedInput(capable)).isTrue()
        assertThat(AssistantCapabilityEvent.supportsOrderedInput(capable.replace(":true}", ":\"true\"}"))).isFalse()
        assertThat(AssistantCapabilityEvent.isResponse(capable, second.chat.roomId, "n")).isFalse()
        assertThat(AssistantCapabilityEvent.isResponse(response.replace("\"first\"", "\"First\""), chat.roomId, "n")).isFalse()
    }

    @Test
    fun encryptedInvitationNeverReplacesAnExistingOrUnknownRoom() = runTest {
        val account = chat.sessionId
        val peer = UserId("@gateway:example.org")
        val client = FakeMatrixClient(sessionId = account)
        var created = 0
        client.createDmResult = { user, encrypted ->
            check(user == peer && encrypted)
            created++
            Result.success(chat.roomId)
        }
        client.givenFindDmResult(Result.success(chat.roomId))
        assertThat(client.createMissingInvitationChat(account, peer) {}).isEqualTo(chat.roomId)
        client.givenFindDmResult(Result.failure(IllegalStateException("offline")))
        assertThat(runCatching { client.createMissingInvitationChat(account, peer) {} }.isFailure).isTrue()
        client.givenFindDmResult(Result.success(null))
        assertThat(runCatching { client.createMissingInvitationChat(account, account) {} }.isFailure).isTrue()
        assertThat(runCatching { client.createMissingInvitationChat(SessionId("@other:example.org"), peer) {} }.isFailure).isTrue()
        var checks = 0
        assertThat(runCatching { client.createMissingInvitationChat(account, peer) { check(++checks < 2) } }.isFailure).isTrue()
        assertThat(created).isEqualTo(0)
        assertThat(client.createMissingInvitationChat(account, peer) {}).isEqualTo(chat.roomId)
        assertThat(created).isEqualTo(1)
    }

}

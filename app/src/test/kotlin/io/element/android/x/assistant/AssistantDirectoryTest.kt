// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import android.app.Application
import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.core.RoomId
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
        directory.selectOperator(first.chat, replace = false)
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
        assertThat(directory.agents(other).first()).hasSize(1)
    }

    @Test
    fun `discovery hints do not authorize a different room or nonce`() {
        val response = """{"v":1,"kind":"response","room_id":"!dm:example.org","request_id":"n","assistant":true,"agent_id":"first"}"""
        assertThat(AssistantCapabilityEvent.isResponse(response, chat.roomId, "n")).isTrue()
        assertThat(AssistantCapabilityEvent.isResponse(response, second.chat.roomId, "n")).isFalse()
        assertThat(AssistantCapabilityEvent.isResponse(response, chat.roomId, "other")).isFalse()
        assertThat(AssistantCapabilityEvent.agentId(response)).isEqualTo("first")
        assertThat(AssistantCapabilityEvent.isResponse(response.replace("\"first\"", "\"First\""), chat.roomId, "n")).isFalse()
    }
}

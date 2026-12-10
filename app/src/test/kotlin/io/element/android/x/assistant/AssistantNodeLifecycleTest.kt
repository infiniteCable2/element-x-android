/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.OpenClawNodeBinding
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.services.appnavstate.api.AppForegroundStateService
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantNodeLifecycleTest {
    @Test
    fun `foreground and concurrent pushes share a link and disabling the Node revokes every wake`() = runTest {
        val chat = AssistantChat(SessionId("@me:example.org"), RoomId("!dm:example.org"), networkNodeEnabled = true)
        val binding = OpenClawNodeBinding(chat.sessionId.value, chat.roomId.value, "@assistant:example.org", "PEER")
        val enabled = MutableStateFlow<AssistantChat?>(chat)
        val visible = MutableStateFlow(false)
        val preferences = mockk<AppPreferencesStore> { every { getAssistantChatFlow() } returns enabled }
        val foreground = mockk<AppForegroundStateService>(relaxUnitFun = true) { every { isInForeground } returns visible }
        val lock = mockk<LockScreenService>(relaxUnitFun = true) {
            every { lockState } returns MutableStateFlow(LockScreenLockState.Unlocked)
            every { isSetupRequired() } returns MutableStateFlow(false)
        }
        var starts = 0
        var closes = 0
        val nodes = mockk<AssistantNodeCoordinator> {
            every { observeSavedBinding(chat.sessionId, chat.roomId) } returns MutableStateFlow(binding)
            coEvery { runStandalone(binding, any()) } coAnswers {
                starts++
                try {
                    awaitCancellation()
                } finally {
                    closes++
                }
            }
        }
        val clock = mockk<AssistantNodeClock> { every { elapsedRealtimeMs() } returns 100L }
        val main = chat.copy(confirmedAssistantUserId = binding.peerUserId, confirmedAssistantDeviceId = binding.peerDeviceId)
        val state = MutableStateFlow(io.element.android.libraries.preferences.api.store.AssistantNavigationState(main = main))
        val navigation = mockk<io.element.android.libraries.preferences.api.store.AssistantNavigation> {
            every { navigation(chat.sessionId) } returns state
        }
        val lifecycle = AssistantNodeLifecycle(backgroundScope, preferences, foreground, lock, nodes, clock, navigation)
        lifecycle.startObserving()
        runCurrent()
        assertThat(starts).isEqualTo(0)
        val first = launch { lifecycle.holdForWake(UUID.randomUUID(), "event", binding) }
        val second = launch { lifecycle.holdForWake(UUID.randomUUID(), "event", binding) }
        runCurrent()
        assertThat(starts).isEqualTo(1)
        visible.value = true
        first.cancel()
        second.cancel()
        runCurrent()
        assertThat(closes).isEqualTo(0)
        visible.value = false
        runCurrent()
        assertThat(closes).isEqualTo(1)

        val wake = launch { lifecycle.holdForWake(UUID.randomUUID(), "event", binding) }
        runCurrent()
        assertThat(starts).isEqualTo(2)
        enabled.value = chat.copy(networkNodeEnabled = false)
        runCurrent()
        assertThat(closes).isEqualTo(2)
        assertThat(wake.isCompleted).isTrue()
        enabled.value = chat
        visible.value = true
        runCurrent()
        assertThat(starts).isEqualTo(3)
        state.value = state.value.copy(main = main.copy(confirmedAssistantDeviceId = "REPLACEMENT"))
        runCurrent()
        assertThat(closes).isEqualTo(3)
        val delayedWake = launch { lifecycle.holdForWake(UUID.randomUUID(), "old-event", binding) }
        runCurrent()
        assertThat(delayedWake.isCompleted).isTrue()
        assertThat(starts).isEqualTo(3)
    }
}

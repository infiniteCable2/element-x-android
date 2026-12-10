/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.androidtoolbox.api.OpenClawNodeBinding
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.di.annotations.AppCoroutineScope
import io.element.android.libraries.preferences.api.store.AssistantNavigation
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.services.appnavstate.api.AppForegroundStateService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

@SingleIn(AppScope::class)
@Inject
class AssistantNodeLifecycle(
    @AppCoroutineScope private val scope: CoroutineScope,
    preferences: AppPreferencesStore,
    private val foreground: AppForegroundStateService,
    private val lockScreen: LockScreenService,
    private val nodes: AssistantNodeCoordinator,
    private val clock: AssistantNodeClock,
    navigation: AssistantNavigation,
) {
    private val wakes = MutableStateFlow(emptyMap<UUID, Wake>())

    @OptIn(ExperimentalCoroutinesApi::class)
    private val enabledBinding = preferences.getAssistantChatFlow()
        .map { chat -> chat?.takeIf { it.networkNodeEnabled }?.let { it.sessionId to it.roomId } }
        .distinctUntilChanged()
        .flatMapLatest { target ->
            if (target == null) flowOf(null) else combine(
                nodes.observeSavedBinding(target.first, target.second),
                navigation.navigation(target.first),
            ) { binding, state -> binding?.takeIf { it.matchesMain(state.main) } }
        }

    fun startObserving() {
        foreground.startObservingForeground()
        val unlockedForeground = flow {
            emit(false)
            lockScreen.awaitInitialLockCheck()
            emitAll(combine(foreground.isInForeground, lockScreen.lockState, lockScreen.isSetupRequired()) { visible, lock, setup ->
                visible && lock == LockScreenLockState.Unlocked && !setup
            })
        }
        scope.launch {
            val current = MutableStateFlow<Availability?>(null)
            combine(enabledBinding, unlockedForeground, wakes) { binding, visible, requests ->
                binding?.let {
                    val activeWakes = requests.values.filter { wake -> wake.binding == binding }
                    if (visible || activeWakes.isNotEmpty()) Availability(binding, visible, activeWakes) else null
                }
            }.onEach { current.value = it }
                .map { it?.binding }
                .distinctUntilChanged()
                .collectLatest { binding ->
                    if (binding != null) nodes.runStandalone(binding) { current.value?.takeIf { it.binding == binding } }
                }
        }
    }

    /** Overlapping worker and foreground lifetimes share one authenticated link. */
    suspend fun holdForWake(id: UUID, eventId: String, binding: OpenClawNodeBinding) {
        val window = 120.seconds
        val wake = Wake(binding, eventId, clock.elapsedRealtimeMs() + window.inWholeMilliseconds)
        wakes.update { it + (id to wake) }
        try {
            withTimeoutOrNull(window) { enabledBinding.first { it != binding } }
        } finally {
            wakes.update { it - id }
        }
    }

    internal data class Wake(val binding: OpenClawNodeBinding, val eventId: String, val expiresAtMs: Long)
    internal data class Availability(val binding: OpenClawNodeBinding, val foreground: Boolean, val wakes: List<Wake>)
}

internal fun OpenClawNodeBinding.matchesMain(chat: AssistantChat?): Boolean =
    chat != null && sessionId == chat.sessionId.value && roomId == chat.roomId.value &&
        peerUserId == chat.confirmedAssistantUserId && peerDeviceId == chat.confirmedAssistantDeviceId

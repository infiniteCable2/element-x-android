/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.content.Context
import dev.zacsweers.metro.Inject
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.di.annotations.AppCoroutineScope
import io.element.android.libraries.di.annotations.ApplicationContext
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.services.appnavstate.api.AppForegroundStateService
import io.element.android.x.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber

@Inject
class AssistantNodeServiceStartup(
    @ApplicationContext private val context: Context,
    @AppCoroutineScope private val scope: CoroutineScope,
    private val preferences: AppPreferencesStore,
    private val foreground: AppForegroundStateService,
    private val lockScreen: LockScreenService,
    private val nodes: AssistantNodeCoordinator,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun startObserving() {
        foreground.startObservingForeground()
        if (BuildConfig.ASSISTANT_NODE_PUSH_TEST) return
        scope.launch {
            lockScreen.awaitInitialLockCheck()
            val canStartService = combine(foreground.isInForeground, lockScreen.lockState, lockScreen.isSetupRequired()) { visible, lock, setupRequired ->
                visible && lock == LockScreenLockState.Unlocked && !setupRequired
            }
            val pairedTarget = preferences.getAssistantChatFlow()
                .map { chat -> chat?.takeIf { it.networkNodeEnabled }?.let { it.sessionId to it.roomId } }
                .distinctUntilChanged()
                .flatMapLatest { target ->
                    if (target == null) flowOf(null)
                    else nodes.observeSavedBinding(target.first, target.second)
                }
            combine(pairedTarget, canStartService) { binding, canStart -> binding.takeIf { canStart } }
                .distinctUntilChanged()
                .collect { binding ->
                    if (binding != null && !AssistantToolboxService.start(context, binding.sessionId, binding.roomId)) {
                        Timber.w("Could not start the foreground service for the Matrix Node")
                    }
                }
        }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.content.Intent
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.androidtoolbox.api.AndroidToolLauncherFactory
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidAppLaunch
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.ChargerStopConfirmation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** Main-thread window lease. The native node transport must separately authorise each invocation. */
@SingleIn(AppScope::class)
@Inject
class AssistantToolSurface(private val factory: AndroidToolLauncherFactory) {
    private var binding: Binding? = null
    private val pendingStop = MutableStateFlow<PendingChargerStop?>(null)
    internal val chargerStop = pendingStop.asStateFlow()
    val launcher = factory.create { binding?.isVisible?.invoke() == true }

    fun forInvocation(lockscreenNavigationOnly: Boolean = false, isAuthorised: () -> Boolean): AndroidToolLauncher {
        val allowed = { binding?.isVisible?.invoke() == true && isAuthorised() }
        val delegate = if (lockscreenNavigationOnly) factory.createLockscreenNavigation(allowed) else factory.create(allowed)
        return object : AndroidToolLauncher by delegate {
            override val requiresBackgroundLocationPermission = lockscreenNavigationOnly

            override fun submit(action: AndroidAppLaunch): AndroidToolResult = handoff { delegate.submit(action) }

            override fun submitIntent(intent: Intent, selectedPackage: String?): AndroidToolResult = handoff { delegate.submitIntent(intent, selectedPackage) }

            override suspend fun confirmChargerStop(deviceKey: String): ChargerStopConfirmation {
                val before = binding ?: return ChargerStopConfirmation.Unavailable
                val isCurrent = { binding === before && !lockscreenNavigationOnly && delegate.isInteractive() }
                if (!isCurrent() || pendingStop.value != null) return ChargerStopConfirmation.Unavailable
                val request = PendingChargerStop(deviceKey, isCurrent)
                pendingStop.value = request
                return try {
                    withTimeoutOrNull(15.seconds) { request.result.await() } ?: ChargerStopConfirmation.Expired
                } finally {
                    if (pendingStop.value === request) pendingStop.value = null
                }
            }

            private fun handoff(action: () -> AndroidToolResult): AndroidToolResult {
                val before = binding
                return action().also {
                    if (it is AndroidToolResult.Success && binding === before) before?.onAppOpened?.invoke()
                }
            }
        }
    }

    fun bind(owner: Any, onAppOpened: () -> Unit = {}, isVisible: () -> Boolean) {
        expireChargerStop()
        binding = Binding(owner, isVisible, onAppOpened)
    }

    fun unbind(owner: Any) {
        if (binding?.owner === owner) {
            expireChargerStop()
            binding = null
        }
    }

    internal fun answerChargerStop(request: PendingChargerStop, approved: Boolean) {
        if (pendingStop.value !== request || request.result.isCompleted) return
        val result = when {
            !request.isCurrent() -> ChargerStopConfirmation.Expired
            approved -> ChargerStopConfirmation.Approved(request.isCurrent)
            else -> ChargerStopConfirmation.Declined
        }
        request.result.complete(result)
    }

    private fun expireChargerStop() {
        pendingStop.value?.result?.complete(ChargerStopConfirmation.Expired)
        pendingStop.value = null
    }

    private data class Binding(val owner: Any, val isVisible: () -> Boolean, val onAppOpened: () -> Unit)
}

internal class PendingChargerStop(val deviceKey: String, val isCurrent: () -> Boolean) {
    val result = CompletableDeferred<ChargerStopConfirmation>()
}

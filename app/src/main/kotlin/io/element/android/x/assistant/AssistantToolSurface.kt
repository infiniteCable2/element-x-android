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
import java.util.UUID

/** Main-thread window lease. The native node transport must separately authorise each invocation. */
@SingleIn(AppScope::class)
@Inject
class AssistantToolSurface(
    private val factory: AndroidToolLauncherFactory,
    private val stopNotification: ChargerStopNotification,
) {
    private var binding: Binding? = null
    private var elementWindow: Binding? = null
    private val pendingStop = MutableStateFlow<PendingChargerStop?>(null)
    internal val chargerStop = pendingStop.asStateFlow()
    private val pendingHandoff = MutableStateFlow<PendingAndroidHandoff?>(null)
    internal val androidHandoff = pendingHandoff.asStateFlow()
    val launcher = factory.create { binding?.isVisible?.invoke() == true }

    fun forInvocation(lockscreenNavigationOnly: Boolean = false, isAuthorised: () -> Boolean): AndroidToolLauncher {
        return invocationLauncher(lockscreenNavigationOnly, profile = false, isAuthorised) { true }
    }

    fun forProfileInvocation(isAuthorised: () -> Boolean, hasForegroundCall: () -> Boolean): AndroidToolLauncher =
        invocationLauncher(lockscreenNavigationOnly = false, profile = true, isAuthorised, hasForegroundCall)

    private fun invocationLauncher(
        lockscreenNavigationOnly: Boolean,
        profile: Boolean,
        isAuthorised: () -> Boolean,
        hasForegroundCall: () -> Boolean,
    ): AndroidToolLauncher {
        fun callVisible() = hasForegroundCall() && binding?.isVisible?.invoke() == true
        val allowed = { isAuthorised() && (callVisible() || profile && elementWindow?.isVisible?.invoke() == true) }
        val delegate = if (lockscreenNavigationOnly) factory.createLockscreenNavigation(allowed) else factory.create(allowed)
        return object : AndroidToolLauncher by delegate {
            override val requiresBackgroundLocationPermission = lockscreenNavigationOnly || profile
            override val permitsBackgroundActions = profile
            override val permitsUserHandoff = profile && !lockscreenNavigationOnly

            override suspend fun requestUserHandoff(
                description: String,
                perform: suspend (AndroidToolLauncher) -> AndroidToolResult,
            ): AndroidToolResult {
                if (!permitsUserHandoff || !isAuthorised()) return interactionFailure()
                val request = PendingAndroidHandoff(description, UUID.randomUUID().toString(), isAuthorised)
                if (!pendingHandoff.compareAndSet(null, request)) {
                    return unavailableHandoff("An Android action is already awaiting confirmation on the phone.")
                }
                try {
                    if (!stopNotification.showAppHandoff(request.token)) {
                        return unavailableHandoff("Enable Toolbox confirmation notifications in Android to approve this action.")
                    }
                    return when (val answer = withTimeoutOrNull(ANDROID_HANDOFF_CONFIRMATION_MS) { request.decision.await() }) {
                        null, AndroidHandoffDecision.Expired -> unavailableHandoff("The Android action expired before confirmation on the phone.")
                        AndroidHandoffDecision.Declined -> AndroidToolResult.Failure(
                            AndroidToolResult.Reason.NOT_AUTHORIZED,
                            "The Android action was declined on the phone.",
                        )
                        is AndroidHandoffDecision.Approved -> {
                            val confirmed = factory.create {
                                pendingHandoff.value === request && isAuthorised() && answer.isWindowVisible()
                            }
                            if (confirmed.isInteractive()) perform(confirmed) else confirmed.interactionFailure()
                        }
                    }
                } finally {
                    pendingHandoff.compareAndSet(request, null)
                    stopNotification.cancel(request.token)
                }
            }

            override fun submit(action: AndroidAppLaunch): AndroidToolResult = handoff { delegate.submit(action) }

            override fun submitIntent(intent: Intent, selectedPackage: String?): AndroidToolResult = handoff { delegate.submitIntent(intent, selectedPackage) }

            override suspend fun confirmChargerStop(deviceKey: String): ChargerStopConfirmation {
                if (lockscreenNavigationOnly || !isAuthorised() || pendingStop.value != null) return ChargerStopConfirmation.Unavailable
                val before = binding
                val request = if (before != null && callVisible() && delegate.isInteractive()) {
                    PendingChargerStop(deviceKey) { binding === before && callVisible() && delegate.isInteractive() }
                } else if (profile) {
                    PendingChargerStop(deviceKey, UUID.randomUUID().toString(), isAuthorised)
                } else return ChargerStopConfirmation.Unavailable
                return awaitChargerStop(request)
            }

            private fun handoff(action: () -> AndroidToolResult): AndroidToolResult {
                val before = binding
                return action().also {
                    if (it is AndroidToolResult.Success && binding === before && callVisible()) before?.onAppOpened?.invoke()
                }
            }
        }
    }

    fun bind(owner: Any, onAppOpened: () -> Unit = {}, isVisible: () -> Boolean) {
        expireChargerStop()
        binding = Binding(owner, isVisible, onAppOpened)
    }

    internal fun bindElementWindow(owner: Any, isVisible: () -> Boolean) {
        elementWindow = Binding(owner = owner, isVisible = isVisible, onAppOpened = {})
    }

    internal fun unbindElementWindow(owner: Any) {
        if (elementWindow?.owner === owner) elementWindow = null
    }

    fun unbind(owner: Any) {
        if (binding?.owner === owner) {
            expireChargerStop()
            binding = null
        }
    }

    internal fun answerChargerStop(request: PendingChargerStop, approved: Boolean) {
        if (request.notificationToken != null) return
        answer(request, approved, request.isCurrent)
    }

    internal fun answerNotifiedChargerStop(request: PendingChargerStop, approved: Boolean, isWindowVisible: () -> Boolean) {
        if (request.notificationToken == null) return
        val window = factory.create(isWindowVisible)
        answer(request, approved) { request.isCurrent() && window.isInteractive() && pendingStop.value === request }
    }

    internal fun expireNotifiedChargerStop(request: PendingChargerStop) {
        if (request.notificationToken != null && pendingStop.value === request) {
            request.result.complete(ChargerStopConfirmation.Expired)
            releaseChargerStop(request)
        }
    }

    internal fun answerAndroidHandoff(request: PendingAndroidHandoff, approved: Boolean, isWindowVisible: () -> Boolean) {
        if (pendingHandoff.value !== request) return
        val answer = when {
            !request.isCurrent() || !isWindowVisible() -> AndroidHandoffDecision.Expired
            approved -> AndroidHandoffDecision.Approved(isWindowVisible)
            else -> AndroidHandoffDecision.Declined
        }
        request.decision.complete(answer)
    }

    internal fun expireAndroidHandoff(request: PendingAndroidHandoff) {
        if (pendingHandoff.value === request) request.decision.complete(AndroidHandoffDecision.Expired)
    }

    private suspend fun awaitChargerStop(request: PendingChargerStop): ChargerStopConfirmation {
        pendingStop.value = request
        val notificationToken = request.notificationToken
        var retainApproval = false
        return try {
            if (notificationToken != null && !stopNotification.show(notificationToken)) return ChargerStopConfirmation.Unavailable
            val result = withTimeoutOrNull(CHARGER_STOP_CONFIRMATION_MS) { request.result.await() } ?: ChargerStopConfirmation.Expired
            retainApproval = notificationToken != null && result is ChargerStopConfirmation.Approved
            result
        } finally {
            if (!retainApproval) releaseChargerStop(request)
        }
    }

    private fun answer(request: PendingChargerStop, approved: Boolean, isCurrent: () -> Boolean) {
        if (pendingStop.value !== request || request.result.isCompleted) return
        val result = when {
            !isCurrent() -> ChargerStopConfirmation.Expired
            approved -> ChargerStopConfirmation.Approved(release = { releaseChargerStop(request) }, isCurrent = isCurrent)
            else -> ChargerStopConfirmation.Declined
        }
        request.result.complete(result)
    }

    private fun expireChargerStop() {
        pendingStop.value?.takeIf { it.notificationToken == null }?.let {
            it.result.complete(ChargerStopConfirmation.Expired)
            releaseChargerStop(it)
        }
    }

    private fun releaseChargerStop(request: PendingChargerStop) {
        if (!pendingStop.compareAndSet(request, null)) return
        request.notificationToken?.let(stopNotification::cancel)
    }

    private data class Binding(val owner: Any, val isVisible: () -> Boolean, val onAppOpened: () -> Unit)
}

internal class PendingChargerStop(val deviceKey: String, val notificationToken: String? = null, val isCurrent: () -> Boolean) {
    val result = CompletableDeferred<ChargerStopConfirmation>()
}

internal class PendingAndroidHandoff(val description: String, val token: String, val isCurrent: () -> Boolean) {
    val decision = CompletableDeferred<AndroidHandoffDecision>()
}

internal sealed interface AndroidHandoffDecision {
    data class Approved(val isWindowVisible: () -> Boolean) : AndroidHandoffDecision
    data object Declined : AndroidHandoffDecision
    data object Expired : AndroidHandoffDecision
}

private fun unavailableHandoff(message: String) = AndroidToolResult.Failure(AndroidToolResult.Reason.DEVICE_INACTIVE, message)

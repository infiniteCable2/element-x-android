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

/** Main-thread window lease. The native node transport must separately authorise each invocation. */
@SingleIn(AppScope::class)
@Inject
class AssistantToolSurface(private val factory: AndroidToolLauncherFactory) {
    private var binding: Binding? = null
    val launcher = factory.create { binding?.isVisible?.invoke() == true }

    fun forInvocation(lockscreenNavigationOnly: Boolean = false, isAuthorised: () -> Boolean): AndroidToolLauncher {
        val allowed = { binding?.isVisible?.invoke() == true && isAuthorised() }
        val delegate = if (lockscreenNavigationOnly) factory.createLockscreenNavigation(allowed) else factory.create(allowed)
        return object : AndroidToolLauncher by delegate {
            override fun submit(action: AndroidAppLaunch): AndroidToolResult = handoff { delegate.submit(action) }

            override fun submitIntent(intent: Intent, selectedPackage: String?): AndroidToolResult = handoff { delegate.submitIntent(intent, selectedPackage) }

            private fun handoff(action: () -> AndroidToolResult): AndroidToolResult {
                val before = binding
                return action().also {
                    if (it is AndroidToolResult.Success && binding === before) before?.onAppOpened?.invoke()
                }
            }
        }
    }

    fun bind(owner: Any, onAppOpened: () -> Unit = {}, isVisible: () -> Boolean) {
        binding = Binding(owner, isVisible, onAppOpened)
    }

    fun unbind(owner: Any) {
        if (binding?.owner === owner) binding = null
    }

    private data class Binding(val owner: Any, val isVisible: () -> Boolean, val onAppOpened: () -> Unit)
}

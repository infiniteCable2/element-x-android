/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.content.Intent
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.features.androidtoolbox.api.AndroidAppLaunch
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AndroidToolbox
import io.element.android.libraries.core.coroutine.CoroutineDispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

@ContributesBinding(AppScope::class)
class DefaultAndroidToolbox(
    modules: Set<AndroidToolModule>,
    private val dispatchers: CoroutineDispatchers,
) : AndroidToolbox {
    private val groups = modules.groupBy { it.capability }.mapValues { (_, group) -> group.flatMap { it.definitions } }
    private val handlers = buildMap {
        for (module in modules) {
            for (definition in module.definitions) {
                check(put(definition.command, module to definition) == null) { "Duplicate Android toolbox command" }
            }
        }
    }

    override fun settingsGroups() = groups

    private fun hasLocationGrant(capability: String, launcher: AndroidToolLauncher, grants: Set<String>) =
        capability != AndroidToolCapabilities.LOCATION || !launcher.requiresBackgroundLocationPermission ||
            AndroidToolCapabilities.LOCATION_BACKGROUND in grants

    override fun catalog(launcher: AndroidToolLauncher, grants: Set<String>) = handlers.values
        .filter { (module, definition) ->
            AndroidToolCapabilities.allows(module.capability, definition, grants) &&
                hasLocationGrant(module.capability, launcher, grants) &&
                module.isAvailable(launcher)
        }
        .mapNotNull { (module, definition) -> module.catalogDefinition(definition, launcher, grants) }
        .sortedBy { it.command }

    override suspend fun execute(command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>): AndroidToolResult =
        withContext(dispatchers.main) {
            val (module, definition) = handlers[command]
                ?: return@withContext AndroidToolResult.Failure(AndroidToolResult.Reason.UNKNOWN_COMMAND, "Unknown Android command.")
            fun allowed(current: Set<String>) = AndroidToolCapabilities.allows(module.capability, definition, current)
            val standalone = launcher === StandaloneAndroidToolLauncher
            fun interactionFailure() = when {
                standalone -> if (StandaloneAndroidToolLauncher.allowsRead(command)) null else StandaloneAndroidToolLauncher.unavailable()
                module.capability == AndroidToolCapabilities.LOCATION && launcher.requiresBackgroundLocationPermission -> null
                !definition.requiresForeground && launcher.permitsBackgroundActions -> null
                launcher.isInteractive() -> null
                else -> launcher.interactionFailure()
            }
            val initialGrants = grants()
            if (!allowed(initialGrants)) {
                return@withContext AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AUTHORIZED, "Enable this Android action in Element first.")
            }
            if (!hasLocationGrant(module.capability, launcher, initialGrants)) {
                return@withContext AndroidToolResult.Failure(
                    AndroidToolResult.Reason.PERMISSION_REQUIRED,
                    "Enable background location requests under Location in the Android Toolbox.",
                )
            }
            val blocked = interactionFailure()
            val useHandoff = blocked != null && !standalone && definition.supportsUserHandoff && launcher.permitsUserHandoff
            if (blocked != null && !useHandoff) return@withContext blocked
            suspend fun liveGrants() = grants().takeIf {
                allowed(it) && hasLocationGrant(module.capability, launcher, it) && (useHandoff || interactionFailure() == null)
            }.orEmpty()
            try {
                module.executionUnavailable(launcher)?.let { return@withContext it }
                val result = if (useHandoff) {
                    executeWithUserHandoff(module, definition, params, launcher, ::liveGrants)
                } else {
                    module.execute(command, params, launcher, ::liveGrants)
                }
                if (result is AndroidToolResult.Success && result.canDisclose != null) {
                    val verify = checkNotNull(result.canDisclose)
                    result.copy(canDisclose = { liveGrants().isNotEmpty() && verify() })
                } else result
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                AndroidToolResult.Failure(AndroidToolResult.Reason.EXECUTION_FAILED, "Android could not execute this command.")
            }
        }

    private suspend fun executeWithUserHandoff(
        module: AndroidToolModule,
        definition: AndroidToolDefinition,
        params: JsonObject,
        launcher: AndroidToolLauncher,
        liveGrants: suspend () -> Set<String>,
    ): AndroidToolResult {
        var proposed: HandoffTarget? = null
        fun propose(target: HandoffTarget): AndroidToolResult {
            if (proposed != null || target.packageName == null) return unavailableToolConsent()
            proposed = target
            return AndroidToolResult.Success(JsonObject(emptyMap()))
        }
        val probe = object : AndroidToolLauncher by launcher {
            override fun submit(action: AndroidAppLaunch) = propose(HandoffTarget.App(action))
            override fun submitIntent(intent: Intent, selectedPackage: String?) = propose(HandoffTarget.Raw(selectedPackage, Intent(intent)))
        }
        val preview = module.execute(definition.command, params, probe, liveGrants)
        if (preview is AndroidToolResult.Failure) return preview
        val expected = proposed ?: return unavailableToolConsent()
        return launcher.requestUserHandoff(definition.description) { confirmed ->
            if (liveGrants().isEmpty()) return@requestUserHandoff unavailableToolConsent()
            module.executionUnavailable(confirmed)?.let { return@requestUserHandoff it }
            val exactLauncher = object : AndroidToolLauncher by confirmed {
                override fun submit(action: AndroidAppLaunch) =
                    if (expected == HandoffTarget.App(action)) confirmed.submit(action) else unavailableToolConsent()

                override fun submitIntent(intent: Intent, selectedPackage: String?): AndroidToolResult {
                    if (expected !is HandoffTarget.Raw || expected.packageName != selectedPackage || !expected.intent.filterEquals(intent)) {
                        return unavailableToolConsent()
                    }
                    return confirmed.submitIntent(intent, selectedPackage)
                }
            }
            // Revalidate the original parameters and explicit app grant after the user acts.
            module.execute(definition.command, params, exactLauncher, liveGrants)
        }
    }

    private sealed interface HandoffTarget {
        val packageName: String?

        data class App(val action: AndroidAppLaunch) : HandoffTarget {
            override val packageName: String get() = action.packageName
        }

        data class Raw(override val packageName: String?, val intent: Intent) : HandoffTarget
    }
}

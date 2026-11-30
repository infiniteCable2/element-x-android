/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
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
            fun interactive() = when {
                standalone -> StandaloneAndroidToolLauncher.allowsRead(command)
                module.capability == AndroidToolCapabilities.LOCATION && launcher.requiresBackgroundLocationPermission -> true
                else -> (!definition.requiresForeground && launcher.permitsBackgroundActions) || launcher.isInteractive()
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
            if (!interactive()) {
                return@withContext if (standalone) StandaloneAndroidToolLauncher.unavailable() else AndroidToolResult.Failure(
                    AndroidToolResult.Reason.DEVICE_INACTIVE, "Unlock the phone and open Element or the assistant to perform this action.",
                )
            }
            suspend fun liveGrants() = grants().takeIf { allowed(it) && hasLocationGrant(module.capability, launcher, it) && interactive() }.orEmpty()
            try {
                module.executionUnavailable(launcher)?.let { return@withContext it }
                val result = module.execute(command, params, launcher, ::liveGrants)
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
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@ContributesIntoSet(AppScope::class)
class MapsNavigationStatusToolModule(private val status: MapsNavigationStatus) : AndroidToolModule {
    override val capability = AndroidToolCapabilities.MAPS_NAVIGATION_STATUS
    override val definitions = listOf(
        AndroidToolDefinition(
            capability,
            "Report the Maps notification. navigationActive is true when observed, false after a successful check with none, or null when unknown. " +
                "Progress is reported bar data in metres. Stops and remaining distance are unknown.",
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", buildJsonObject {})
            },
            enabledWithLegacyGroup = true,
        ),
    )

    override fun isAvailable(launcher: AndroidToolLauncher) = launcher.isAppAvailable(MAPS_PACKAGE)

    override suspend fun execute(
        command: String,
        params: JsonObject,
        launcher: AndroidToolLauncher,
        grants: suspend () -> Set<String>,
    ): AndroidToolResult {
        if (params.isNotEmpty()) {
            return AndroidToolResult.Failure(AndroidToolResult.Reason.INVALID_PARAMS, "Maps navigation status takes no parameters.")
        }
        val snapshot = status.snapshot()
        val revision = snapshot.revision
        val payload = buildJsonObject {
            put("status", snapshot.state.wireValue)
            put("source", "android_notification")
            put("navigationActive", when (snapshot.state) {
                MapsNavigationSnapshot.State.Observed -> JsonPrimitive(true)
                MapsNavigationSnapshot.State.None -> JsonPrimitive(false)
                MapsNavigationSnapshot.State.Unknown -> JsonNull
            })
            snapshot.observation?.let { observation ->
                put("observedAtMs", observation.observedAtMs)
                put("notificationPostedAtMs", observation.notificationPostedAtMs)
                observation.instruction?.let { put("instruction", it) }
                observation.arrivalTime?.let { put("arrivalTime", it) }
                observation.progress?.let { progress ->
                    put("progress", buildJsonObject {
                        progress.progressMeters?.let { put("progressMeters", it) }
                        progress.maxMeters?.let { put("maxMeters", it) }
                        progress.indeterminate?.let { put("indeterminate", it) }
                        progress.segmentLengthsMeters?.let { lengths ->
                            put("segments", buildJsonArray {
                                lengths.forEach { length -> add(buildJsonObject { put("lengthMeters", length) }) }
                            })
                        }
                    })
                }
            }
        }
        return AndroidToolResult.Success(payload) {
            capability in grants() && launcher.isInteractive() && status.snapshot().revision == revision
        }
    }
}

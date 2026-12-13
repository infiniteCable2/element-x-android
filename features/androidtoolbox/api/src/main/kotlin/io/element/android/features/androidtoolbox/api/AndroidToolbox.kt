/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.api

import android.content.Intent
import kotlinx.serialization.json.JsonObject

/** Local Android adapters. The caller owns authenticated device/session binding and invocation IDs. */
interface AndroidToolbox {
    fun settingsGroups(): Map<String, List<AndroidToolDefinition>> = emptyMap()
    fun catalog(launcher: AndroidToolLauncher, grants: Set<String>): List<AndroidToolDefinition>
    suspend fun execute(command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>): AndroidToolResult
}

data class AndroidToolDefinition(
    val command: String,
    val description: String,
    val parameters: JsonObject,
    val requiresForeground: Boolean = true,
    val enabledWithLegacyGroup: Boolean = false,
    val requiresTargetApp: Boolean = false,
    private val selectionCommand: String? = null,
    val nodePluginId: String = "android-toolbox",
    val supportsAppHandoff: Boolean = false,
    /** Static string resource owned by this command. Never derive activity from arguments or app names. */
    val activityLabel: Int? = null,
) {
    val selectionKey: String
        get() {
            val selected = selectionCommand ?: command
            return if (enabledWithLegacyGroup) "$selected.disabled" else selected
        }
    fun isSelected(grants: Set<String>): Boolean = (selectionKey in grants) != enabledWithLegacyGroup
}

/** Each module contributes commands to the same dispatcher and permission boundary. */
interface AndroidToolModule {
    val capability: String
    val definitions: List<AndroidToolDefinition>
    fun isAvailable(launcher: AndroidToolLauncher): Boolean
    fun catalogDefinition(definition: AndroidToolDefinition, launcher: AndroidToolLauncher, grants: Set<String>): AndroidToolDefinition? = definition
    fun executionUnavailable(launcher: AndroidToolLauncher): AndroidToolResult.Failure? = if (isAvailable(launcher)) null else {
        AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AVAILABLE, "The required Android app is unavailable.")
    }
    suspend fun execute(
        command: String,
        params: JsonObject,
        launcher: AndroidToolLauncher,
        grants: suspend () -> Set<String> = { emptySet() },
    ): AndroidToolResult
}

data class AndroidAppLaunch(val packageName: String, val uri: String)

/** Local adapter for Android intents, interactive surfaces and operation-specific confirmations. */
interface AndroidToolLauncher {
    val requiresBackgroundLocationPermission: Boolean get() = false
    val permitsBackgroundActions: Boolean get() = false
    val permitsAppHandoff: Boolean get() = false

    fun isInteractive(): Boolean
    /** Explains a failed [isInteractive] check without granting any new launch authority. */
    fun interactionFailure(): AndroidToolResult.Failure = AndroidToolResult.Failure(
        AndroidToolResult.Reason.DEVICE_INACTIVE,
        "Open Element or the local assistant on the phone to perform this action.",
    )
    fun isAppAvailable(packageName: String): Boolean
    suspend fun handoffToApp(
        description: String,
        perform: suspend (AndroidToolLauncher) -> AndroidToolResult,
    ): AndroidToolResult = interactionFailure()
    fun submit(action: AndroidAppLaunch): AndroidToolResult
    fun submitIntent(intent: Intent, selectedPackage: String?): AndroidToolResult = AndroidToolResult.Failure(
        AndroidToolResult.Reason.UNSUPPORTED,
        "This Android surface cannot open the requested action.",
    )
    suspend fun confirmChargerStop(deviceKey: String): ChargerStopConfirmation = ChargerStopConfirmation.Unavailable
}

sealed interface ChargerStopConfirmation {
    class Approved(val release: () -> Unit = {}, val isCurrent: () -> Boolean) : ChargerStopConfirmation
    data object Declined : ChargerStopConfirmation
    data object Expired : ChargerStopConfirmation
    data object Unavailable : ChargerStopConfirmation
}

fun interface AndroidToolLauncherFactory {
    fun create(isVisible: () -> Boolean): AndroidToolLauncher

    fun createForAppHandoff(isAuthorised: () -> Boolean): AndroidToolLauncher? = null
}

sealed interface AndroidToolResult {
    data class Success(val payload: JsonObject, val canDisclose: (suspend () -> Boolean)? = null) : AndroidToolResult
    data class Failure(val reason: Reason, val message: String) : AndroidToolResult

    enum class Reason {
        UNKNOWN_COMMAND,
        INVALID_PARAMS,
        NOT_AVAILABLE,
        NOT_AUTHORIZED,
        PERMISSION_REQUIRED,
        DEVICE_INACTIVE,
        ACTIVITY_START_DENIED,
        UNSUPPORTED,
        TARGET_REQUIRED,
        EXECUTION_FAILED,
        GO_E_WIFI_UNAVAILABLE,
        GO_E_WIFI_NOT_APPROVED,
        GO_E_WIFI_CHANGED,
        GO_E_DEVICE_NOT_APPROVED,
        GO_E_TARGET_REQUIRED,
        GO_E_DISCOVERY_FAILED,
        GO_E_DISCOVERY_TIMEOUT,
        GO_E_DISCOVERY_NETWORK_MISMATCH,
        GO_E_DISCOVERY_SERIAL_MISSING,
        GO_E_DISCOVERY_SERIAL_MISMATCH,
        GO_E_DISCOVERY_UNRESOLVED,
        GO_E_SERVICE_MISMATCH,
        GO_E_HTTP_TIMEOUT,
        GO_E_HTTP_UNREACHABLE,
        GO_E_HTTP_REJECTED,
        GO_E_INVALID_RESPONSE,
        GO_E_IDENTITY_MISMATCH,
        GO_E_STOP_DECLINED,
        GO_E_CONFIRMATION_EXPIRED,
        GO_E_HISTORY_UNAVAILABLE,
    }
}

internal val privateReadingAlreadyDelivered = AndroidToolResult.Failure(
    AndroidToolResult.Reason.NOT_AVAILABLE,
    "This private reading was already returned. Make a new authorized request for a current measurement.",
)

object AndroidToolCapabilities {
    const val MAPS = "maps"
    const val MAPS_NAVIGATION_STATUS = "maps.navigation_status"
    const val MAPS_DISABLED = "maps.category.disabled"
    const val CLOCK = "clock"
    const val CLOCK_ALARM_NEXT = "clock.alarm.next"
    const val CLOCK_TIMER_CURRENT = "clock.timer.current"
    const val CALENDAR = "calendar"
    const val SMS = "sms"
    const val EMAIL = "email"
    const val PHONE = "phone"
    const val MEDIA = "media"
    const val LOCATION = "location"
    const val LOCATION_PRECISE = "location.precise"
    const val LOCATION_BACKGROUND = "location.background"
    const val NETWORK = "network"
    const val NETWORK_DEVICE_READ = "network.device.read"
    const val NETWORK_DEVICE_READ_V2 = "network.device.read.v2"
    const val NETWORK_DEVICE_HISTORY = "network.device.history.v1"
    const val NETWORK_DEVICE_STOP = "network.device.stop.v1"
    const val DEVICE = "device"
    const val DEVICE_LIGHT = "device.sensors.light"
    const val DEVICE_PRESSURE = "device.sensors.pressure"
    const val DEVICE_ACCELERATION = "device.sensors.linear_acceleration"
    const val DEVICE_GYROSCOPE = "device.sensors.gyroscope"
    const val NOTIFICATIONS = "android.notifications"

    fun mapsEnabled(grants: Set<String>): Boolean =
        MAPS_DISABLED !in grants && (MAPS in grants || MAPS_NAVIGATION_STATUS in grants)

    fun allows(capability: String, definition: AndroidToolDefinition, grants: Set<String>): Boolean =
        capability in grants && definition.isSelected(grants) &&
            ((capability != MAPS && capability != MAPS_NAVIGATION_STATUS) || mapsEnabled(grants))
}

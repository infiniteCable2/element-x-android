/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.preferences.api.store

import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId

/** A device-local assistant target; it is independent of the chat bubble. */
data class AssistantChat(
    val sessionId: SessionId,
    val roomId: RoomId,
    val voiceEnabled: Boolean = false,
    val toolCapabilities: Set<String> = emptySet(),
    val wakeWordWhileLocked: Boolean = false,
    val mapsNavigationHistoryEnabled: Boolean = false,
    val toolApps: Map<String, List<AssistantToolApp>> = emptyMap(),
    val toolDefaultAppAliases: Map<String, String> = emptyMap(),
    val toolCalendarIds: Set<Long> = emptySet(),
    val goEChargerSerials: Set<String> = emptySet(),
    val networkNodeEnabled: Boolean = false,
    val approvedWifiAccessPoints: Map<String, String> = emptyMap(),
    val toolboxEnabled: Boolean = true,
    val confirmedAssistantUserId: String? = null,
    val confirmedAssistantDeviceId: String? = null,
    // Older selections predate the master switch and retain their existing network grant.
    val networkAccessEnabled: Boolean? = null,
    val deviceWifiGrants: Set<AssistantWifiGrant> = emptySet(),
) {
    val networkAccessAllowed: Boolean get() = networkAccessEnabled ?: ("network" in toolCapabilities)

    fun permitsCharger(serial: String, key: String): Boolean =
        serial in goEChargerSerials && key in approvedWifiAccessPoints && AssistantWifiGrant.charger(serial, key) in deviceWifiGrants

    fun hasChargerAt(key: String?): Boolean = key != null && goEChargerSerials.any { permitsCharger(it, key) }

    fun hasChargerBinding(): Boolean = approvedWifiAccessPoints.keys.any(::hasChargerAt)

    fun hasSameTargetAs(other: AssistantChat): Boolean = sessionId == other.sessionId && roomId == other.roomId

    fun hasSameConfirmedAssistantAs(other: AssistantChat): Boolean = hasSameTargetAs(other) &&
        confirmedAssistantUserId != null && confirmedAssistantUserId == other.confirmedAssistantUserId &&
        confirmedAssistantDeviceId != null && confirmedAssistantDeviceId == other.confirmedAssistantDeviceId
}

data class AssistantToolApp(val alias: String, val packageName: String, val commands: Set<String> = emptySet(), val enabled: Boolean = true)

/** Device-local permission for one provider target on one approved access point. */
data class AssistantWifiGrant(val provider: String, val deviceKey: String, val accessPointKey: String) {
    companion object {
        fun charger(serial: String, key: String) = AssistantWifiGrant("go-e", serial, key)
    }
}

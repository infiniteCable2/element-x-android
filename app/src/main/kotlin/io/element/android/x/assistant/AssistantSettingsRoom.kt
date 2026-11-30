/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.roomlist.RoomSummary

internal data class AssistantSettingsRoom(
    val sessionId: SessionId,
    val roomId: RoomId,
    val displayName: String?,
) {
    val label: String get() = displayName ?: roomId.value
}

internal fun resolveAssistantSettingsRoom(
    activeAccount: SessionId,
    owner: SessionId?,
    roomId: RoomId?,
    rooms: List<RoomSummary>,
    previous: AssistantSettingsRoom?,
): AssistantSettingsRoom? {
    if (owner != activeAccount || roomId == null) return null
    val name = rooms.firstOrNull { it.roomId == roomId }?.settingsDisplayName()
        ?: previous?.takeIf { it.sessionId == activeAccount && it.roomId == roomId }?.displayName
    return AssistantSettingsRoom(activeAccount, roomId, name)
}

internal fun RoomSummary.settingsDisplayName(): String? = info.name?.takeUnless(String::isBlank)
    ?: info.heroes.firstNotNullOfOrNull { it.displayName?.takeUnless(String::isBlank) }

internal fun RoomSummary.settingsName() = settingsDisplayName() ?: roomId.value

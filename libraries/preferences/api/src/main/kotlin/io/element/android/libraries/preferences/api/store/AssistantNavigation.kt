// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.libraries.preferences.api.store

import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.room.CurrentUserMembership
import io.element.android.libraries.matrix.api.roomlist.RoomSummary
import kotlinx.coroutines.flow.Flow

data class AssistantNavigationState(
    val visible: Boolean = false,
    val main: AssistantChat? = null,
    val chats: Map<RoomId, AssistantChat> = emptyMap(),
) {
    fun contains(room: RoomSummary): Boolean {
        val chat = chats[room.roomId] ?: return false
        val info = room.info
        return visible && info.currentUserMembership == CurrentUserMembership.JOINED && info.isDirect &&
            info.isEncrypted == true && info.joinedMembersCount == 2L &&
            (info.heroes.isEmpty() || info.heroes.any { it.userId.value == chat.confirmedAssistantUserId })
    }
}

interface AssistantNavigation {
    fun navigation(account: SessionId): Flow<AssistantNavigationState>
    suspend fun setVisible(account: SessionId, visible: Boolean)
}

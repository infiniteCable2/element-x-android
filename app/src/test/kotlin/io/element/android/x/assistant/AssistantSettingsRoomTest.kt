/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.test.room.aRoomInfo
import io.element.android.libraries.matrix.test.room.aRoomSummary
import org.junit.Test

class AssistantSettingsRoomTest {
    private val account = SessionId("@owner:example.org")
    private val otherAccount = SessionId("@other:example.org")
    private val room = RoomId("!selected:example.org")
    private val otherRoom = RoomId("!different:example.org")

    @Test
    fun `selection stays visible when the room list drops and receives the renamed display name`() {
        val selected = resolveAssistantSettingsRoom(account, account, room, listOf(summary(room, "Original name")), null)
        assertThat(selected?.label).isEqualTo("Original name")
        val missing = resolveAssistantSettingsRoom(account, account, room, emptyList(), selected)
        assertThat(missing).isEqualTo(selected)
        val renamed = resolveAssistantSettingsRoom(account, account, room, listOf(summary(room, "New name")), missing)
        assertThat(renamed?.roomId).isEqualTo(room)
        assertThat(renamed?.label).isEqualTo("New name")
    }

    @Test
    fun `the cached name cannot mark another account or room even when a room ID repeats`() {
        val selected = resolveAssistantSettingsRoom(account, account, room, listOf(summary(room, "Private room name")), null)
        val otherAccountRooms = listOf(summary(room, "Another account's view"))
        assertThat(resolveAssistantSettingsRoom(otherAccount, account, room, otherAccountRooms, selected)).isNull()
        val moved = resolveAssistantSettingsRoom(otherAccount, otherAccount, room, emptyList(), selected)
        assertThat(moved?.label).isEqualTo(room.value)
        val otherSelection = resolveAssistantSettingsRoom(account, account, otherRoom, emptyList(), selected)
        assertThat(otherSelection?.label).isEqualTo(otherRoom.value)
    }

    private fun summary(id: RoomId, name: String) = aRoomSummary(info = aRoomInfo(id = id, name = name))
}

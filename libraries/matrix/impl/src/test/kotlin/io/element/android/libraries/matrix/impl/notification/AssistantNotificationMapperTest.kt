/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.impl.notification

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.notification.AssistantNoticeKind
import io.element.android.libraries.matrix.api.notification.NotificationContent
import io.element.android.libraries.matrix.api.timeline.item.event.NoticeMessageType
import io.element.android.libraries.matrix.impl.fixtures.factories.aRustNotificationItem
import io.element.android.libraries.matrix.impl.fixtures.factories.aRustNotificationRoomInfo
import io.element.android.libraries.matrix.test.AN_EVENT_ID
import io.element.android.libraries.matrix.test.A_ROOM_ID
import io.element.android.libraries.matrix.test.A_SESSION_ID
import io.element.android.services.toolbox.test.systemclock.FakeSystemClock
import org.junit.Test

class AssistantNotificationMapperTest {
    private val question = """{"type":"m.room.message","content":{"body":"Private question text",""" +
        """"com.openclaw.question":{"version":1,"type":"question.request","id":"q"}}}"""
    private fun map(raw: String, encrypted: Boolean = true): NotificationContent {
        val item = aRustNotificationItem(rawEvent = raw, roomInfo = aRustNotificationRoomInfo(isEncrypted = encrypted))
        return NotificationMapper(FakeSystemClock()).map(A_SESSION_ID, AN_EVENT_ID, A_ROOM_ID, item).getOrThrow().content
    }

    @Test
    fun `encrypted structured question never copies private content into notification body`() {
        val message = map(question) as NotificationContent.MessageLike.RoomMessage
        assertThat(message.assistantNotice).isEqualTo(AssistantNoticeKind.Question)
        assertThat(message.messageType).isEqualTo(NoticeMessageType("", null))
    }

    @Test
    fun `unencrypted or unsupported hints keep the ordinary notification path`() {
        assertThat((map(question, encrypted = false) as NotificationContent.MessageLike.RoomMessage).assistantNotice).isNull()
        assertThat((map(question.replace("question.request", "unknown")) as NotificationContent.MessageLike.RoomMessage).assistantNotice).isNull()
    }
}

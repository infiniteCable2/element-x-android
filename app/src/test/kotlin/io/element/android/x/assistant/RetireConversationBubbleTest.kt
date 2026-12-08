// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.push.api.notifications.NotificationIdProvider
import io.element.android.libraries.push.impl.notifications.factories.NotificationCreator
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = Application::class, sdk = [30])
class RetireConversationBubbleTest : RobolectricTest() {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val room = RoomId("!dm:example.org")
    private val account = SessionId("@me:example.org")

    private fun post(withMessage: Boolean): NotificationManager {
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel("chat", "Chat", NotificationManager.IMPORTANCE_DEFAULT))
        context.getSharedPreferences("conversation_bubble", Context.MODE_PRIVATE).edit()
            .putString("room_id", room.value).putString("session_id", account.value).commit()
        val icon = Icon.createWithResource(context, android.R.drawable.ic_dialog_info)
        val intent = PendingIntent.getActivity(context, 0, Intent("open.chat").setPackage(context.packageName), 0)
        val sender = Person.Builder().setName("Assistant").build()
        val style = Notification.MessagingStyle(sender)
        if (withMessage) style.addMessage("Test message", 1, sender)
        val message = Notification.Builder(context, "chat").setSmallIcon(icon).setStyle(style)
            .setBubbleMetadata(Notification.BubbleMetadata.Builder(intent, icon).setSuppressNotification(!withMessage).build()).build()
        manager.notify(NotificationCreator.messageTag(room, null), NotificationIdProvider.getRoomMessagesNotificationId(account), message)
        return manager
    }

    @Test
    fun `remove the silent placeholder on upgrade`() {
        val manager = post(withMessage = false)
        retireConversationBubble(context)
        assertThat(manager.activeNotifications).isEmpty()
        assertThat(context.getSharedPreferences("conversation_bubble", Context.MODE_PRIVATE).all).isEmpty()
    }

    @Test
    fun `keep actual messages under the same tag and id`() {
        val manager = post(withMessage = true)
        retireConversationBubble(context)
        retireConversationBubble(context)
        val kept = manager.activeNotifications.single().notification
        assertThat(kept.bubbleMetadata).isNull()
        val style = androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(kept)
        assertThat(style?.messages?.single()?.text.toString()).isEqualTo("Test message")
    }
}

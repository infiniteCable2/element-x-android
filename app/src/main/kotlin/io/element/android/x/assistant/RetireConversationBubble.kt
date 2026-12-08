// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.push.api.notifications.NotificationIdProvider
import io.element.android.libraries.push.impl.notifications.factories.NotificationCreator

/** Run before notification observers start. The placeholder and real messages shared a tag and ID. */
internal fun retireConversationBubble(context: Context) {
    val preferences = context.getSharedPreferences("conversation_bubble", Context.MODE_PRIVATE)
    val room = preferences.getString("room_id", null) ?: return
    val account = preferences.getString("session_id", null) ?: return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val tag = NotificationCreator.messageTag(RoomId(room), null)
        val id = NotificationIdProvider.getRoomMessagesNotificationId(SessionId(account))
        val notification = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == id }?.notification
        if (notification?.bubbleMetadata != null) {
            val messages = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)?.messages
            if (messages != null && messages.isEmpty() && notification.bubbleMetadata?.isNotificationSuppressed == true) {
                manager.cancel(tag, id)
            } else if (manager.areNotificationsEnabled()) {
                val ordinary = Notification.Builder.recoverBuilder(context, notification)
                    .setBubbleMetadata(null).setOnlyAlertOnce(true).build()
                try {
                    manager.notify(tag, id, ordinary)
                } catch (_: SecurityException) {
                    // Android may revoke notification access between the check and the update.
                }
            }
        }
    }
    preferences.edit().clear().apply()
}

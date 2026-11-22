/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import io.element.android.libraries.architecture.bindings
import io.element.android.x.R
import io.element.android.x.di.AppBindings

internal object AssistantCallNotification {
    private const val CHANNEL = "assistant-call-return"
    private const val ID = 19714

    fun show(context: Context, attemptId: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val title = context.getString(R.string.screen_assistant_chat_title)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW).apply {
                lockscreenVisibility = NotificationCompat.VISIBILITY_SECRET
            })
        }
        val open = PendingIntent.getActivity(
            context,
            ID,
            Intent(context, ReopenAssistantActivity::class.java).putExtra(ReopenAssistantActivity.ATTEMPT, attemptId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.screen_assistant_voice_reopen))
            .setContentIntent(open)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setOngoing(true)
            .setSilent(true)
            .build()
        runCatching { manager.notify(ID, notification) }
    }

    fun hide(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }
}

class ReopenAssistantActivity : Activity() {
    private val attemptId get() = intent.getStringExtra(ATTEMPT)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = attemptId
        if (id != null && bindings<AppBindings>().assistantVoiceController().canReopen(id)) {
            AssistantVoiceService.reopen(id)
        }
        finish()
    }

    internal companion object {
        const val ATTEMPT = "assistantAttempt"
    }
}

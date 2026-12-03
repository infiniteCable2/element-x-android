/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.zacsweers.metro.Inject
import io.element.android.libraries.designsystem.utils.CommonDrawables
import io.element.android.libraries.di.annotations.ApplicationContext
import io.element.android.x.R

internal const val CHARGER_STOP_CONFIRMATION_MS = 15_000L
internal const val ANDROID_HANDOFF_CONFIRMATION_MS = 15_000L

@Inject
class ChargerStopNotification(@ApplicationContext private val context: Context) {
    fun show(token: String): Boolean = show(
        token, ChargerStopConfirmationActivity::class.java, CHARGER_STOP_INTENT_SCHEME, CHANNEL,
        R.string.screen_assistant_go_e_stop_confirm, R.string.screen_assistant_go_e_stop_review, CHARGER_STOP_CONFIRMATION_MS,
    )

    fun showAppHandoff(token: String): Boolean = show(
        token, AndroidHandoffConfirmationActivity::class.java, ANDROID_HANDOFF_INTENT_SCHEME, HANDOFF_CHANNEL,
        R.string.screen_assistant_handoff_title, R.string.screen_assistant_handoff_notification, ANDROID_HANDOFF_CONFIRMATION_MS,
    )

    private fun show(
        token: String,
        activityClass: Class<out Activity>,
        scheme: String,
        channelId: String,
        titleId: Int,
        textId: Int,
        timeoutMs: Long,
    ): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return@runCatching false
        val manager = NotificationManagerCompat.from(context)
        val title = context.getString(titleId)
        val channel = NotificationChannelCompat.Builder(channelId, NotificationManagerCompat.IMPORTANCE_DEFAULT)
            .setName(title)
            .build()
        manager.createNotificationChannel(channel)
        if (!manager.areNotificationsEnabled() ||
            manager.getNotificationChannelCompat(channelId)?.importance == NotificationManagerCompat.IMPORTANCE_NONE
        ) return@runCatching false
        val activity = Intent(context, activityClass)
            .setData(Uri.fromParts(scheme, token, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val tap = PendingIntent.getActivity(context, 0, activity, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(CommonDrawables.ic_notification)
            .setContentTitle(title)
            .setContentText(context.getString(textId))
            .setContentIntent(tap)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setAutoCancel(true)
            .setTimeoutAfter(timeoutMs)
            .build()
        manager.notify(token, NOTIFICATION_ID, notification)
        true
    }.getOrDefault(false)

    fun cancel(token: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(token, NOTIFICATION_ID) }
    }

    companion object {
        private const val CHANNEL = "assistant_charger_stop"
        private const val HANDOFF_CHANNEL = "assistant_android_handoff"
        private const val NOTIFICATION_ID = 1
    }
}

internal const val CHARGER_STOP_INTENT_SCHEME = "element-charger-stop"
internal const val ANDROID_HANDOFF_INTENT_SCHEME = "element-android-handoff"

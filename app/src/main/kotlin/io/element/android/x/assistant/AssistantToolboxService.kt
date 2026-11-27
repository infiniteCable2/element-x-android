/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.designsystem.utils.CommonDrawables
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.push.api.notifications.ForegroundServiceType
import io.element.android.libraries.push.api.notifications.NotificationIdProvider
import io.element.android.x.R
import io.element.android.x.di.AppBindings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** A user-started Matrix data session with a separate, process-local lifetime. */
class AssistantToolboxService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var link: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != START) {
            scope.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        if (link?.isActive == true) return START_NOT_STICKY
        val sessionId = intent.getStringExtra(SESSION)
        val roomId = intent.getStringExtra(ROOM)
        if (sessionId == null || roomId == null || !showNotification()) {
            stopSelf()
            return START_NOT_STICKY
        }
        link = scope.launch {
            try {
                bindings<AppBindings>().assistantNodeCoordinator().runStandalone(sessionId, roomId)
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        scope.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun showNotification(): Boolean = runCatching {
        val manager = NotificationManagerCompat.from(this)
        val title = getString(R.string.screen_assistant_settings_tools)
        val channel = NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(title)
            .build()
        manager.createNotificationChannel(channel)
        val stop = PendingIntent.getService(
            this, 0, Intent(this, AssistantToolboxService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(CommonDrawables.ic_notification)
            .setContentTitle(title)
            .setContentText(getString(R.string.screen_assistant_toolbox_standalone_notification))
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, getString(R.string.screen_assistant_toolbox_standalone_stop), stop)
            .build()
        ServiceCompat.startForeground(
            this,
            NotificationIdProvider.getForegroundServiceNotificationId(ForegroundServiceType.ANDROID_TOOLBOX),
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            },
        )
    }.isSuccess

    companion object {
        private const val CHANNEL = "assistant_toolbox_standalone"
        private const val START = "startToolbox"
        private const val STOP = "stopToolbox"
        private const val SESSION = "session"
        private const val ROOM = "room"

        fun start(context: Context, chat: AssistantChat): Boolean = runCatching {
            val intent = Intent(context, AssistantToolboxService::class.java)
                .setAction(START)
                .putExtra(SESSION, chat.sessionId.value)
                .putExtra(ROOM, chat.roomId.value)
            ContextCompat.startForegroundService(context, intent)
        }.isSuccess

        fun stop(context: Context) {
            context.stopService(Intent(context, AssistantToolboxService::class.java))
        }
    }
}

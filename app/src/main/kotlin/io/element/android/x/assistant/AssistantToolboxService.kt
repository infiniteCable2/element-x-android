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
import io.element.android.x.BuildConfig
import io.element.android.x.R
import io.element.android.x.di.AppBindings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Keeps the enabled Matrix Node running when the app leaves the foreground. */
class AssistantToolboxService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var link: Job? = null
    private var target: Target? = null
    private var latestStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (BuildConfig.ASSISTANT_NODE_PUSH_TEST) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        latestStartId = startId
        // Android restarts a sticky service with a null intent once the previous start has been delivered.
        if (intent == null) return startMode(startLink(null, startId))
        val requested = intent.target()
        if (requested == null) {
            if (link?.isActive != true) stopSelf(startId)
            return startMode(link?.isActive == true)
        }
        return when (intent.action) {
            START -> startMode(startLink(requested, startId))
            STOP -> {
                val stopping = link
                // The neutral restoration notification has no stop action. Ignore an old action if
                // a different target is active or is still being restored.
                if (stopping?.isActive == true && target != requested) return START_STICKY
                scope.launch {
                    val preferences = bindings<AppBindings>().preferencesStore()
                    val selected = preferences.getAssistantChatFlow().first()
                    if (selected != null && requested.isEnabledFor(selected)) {
                        preferences.setAssistantNetworkNodeEnabled(selected, false)
                    }
                    if (link === stopping) stopping?.cancel()
                    stopSelf(startId)
                }
                // If the process dies before the preference write, Android should replay the stop
                // command instead of doing a normal sticky restoration.
                START_REDELIVER_INTENT
            }
            else -> {
                if (link?.isActive != true) stopSelf(startId)
                startMode(link?.isActive == true)
            }
        }
    }

    private fun startMode(keepStarted: Boolean) = if (keepStarted) START_STICKY else START_NOT_STICKY

    private fun startLink(requested: Target?, startId: Int): Boolean {
        if (link?.isActive == true && (requested == null || target == requested)) return true
        val previous = link
        if (!showNotification(requested)) {
            previous?.cancel()
            stopSelf(startId)
            return false
        }
        target = requested
        link = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                val restored = requested ?: restoreTarget() ?: return@launch
                if (requested == null) {
                    if (!showNotification(restored)) return@launch
                    target = restored
                }
                keepNodeConnected(restored, currentCoroutineContext().job)
            } finally {
                if (link === currentCoroutineContext().job) stopSelf(latestStartId)
            }
        }
        previous?.cancel()
        link?.start()
        return link?.isActive == true
    }

    private suspend fun restoreTarget(): Target? = bindings<AppBindings>().preferencesStore().getAssistantChatFlow().first()
        ?.takeIf { it.networkNodeEnabled }
        ?.let { Target(it.sessionId.value, it.roomId.value) }

    private suspend fun keepNodeConnected(requested: Target, serviceLink: Job) = coroutineScope {
        val app = bindings<AppBindings>()
        val selected = app.preferencesStore().getAssistantChatFlow()
        if (!requested.isEnabledFor(selected.first())) return@coroutineScope
        val revoke = launch(start = CoroutineStart.UNDISPATCHED) {
            selected.first { !requested.isEnabledFor(it) }
            // A new enable may arrive while the old link is still sending its bounded close.
            serviceLink.cancel()
        }
        try {
            app.assistantNodeCoordinator().runStandalone(requested.sessionId, requested.roomId)
        } finally {
            revoke.cancel()
        }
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

    private fun showNotification(requested: Target?): Boolean = runCatching {
        val manager = NotificationManagerCompat.from(this)
        val title = getString(R.string.screen_network_settings_node)
        val channel = NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(title)
            .setSound(null, null)
            .setShowBadge(false)
            .build()
        manager.createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(CommonDrawables.ic_notification)
            .setContentTitle(title)
            .setContentText(getString(R.string.screen_assistant_toolbox_standalone_notification))
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .apply {
                if (requested != null) {
                    val stop = PendingIntent.getService(
                        this@AssistantToolboxService,
                        0,
                        Intent(this@AssistantToolboxService, AssistantToolboxService::class.java).setAction(STOP)
                            .putExtra(SESSION, requested.sessionId)
                            .putExtra(ROOM, requested.roomId),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
                    )
                    addAction(0, getString(R.string.screen_assistant_toolbox_standalone_stop), stop)
                }
            }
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

    private fun Intent.target() = getStringExtra(SESSION)?.let { session ->
        getStringExtra(ROOM)?.let { room -> Target(session, room) }
    }

    private data class Target(val sessionId: String, val roomId: String) {
        fun isEnabledFor(chat: AssistantChat?) = chat != null &&
            chat.networkNodeEnabled && chat.sessionId.value == sessionId && chat.roomId.value == roomId
    }

    companion object {
        private const val CHANNEL = "assistant_toolbox_standalone"
        private const val START = "startToolbox"
        private const val STOP = "stopToolbox"
        private const val SESSION = "session"
        private const val ROOM = "room"

        fun start(context: Context, sessionId: String, roomId: String): Boolean = runCatching {
            val intent = Intent(context, AssistantToolboxService::class.java)
                .setAction(START)
                .putExtra(SESSION, sessionId)
                .putExtra(ROOM, roomId)
            ContextCompat.startForegroundService(context, intent)
        }.isSuccess

    }
}

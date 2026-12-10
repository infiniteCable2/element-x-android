/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import io.element.android.features.androidtoolbox.api.OpenClawNodeBinding
import io.element.android.libraries.di.annotations.ApplicationContext
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.notification.NotificationContent
import io.element.android.libraries.matrix.api.notification.NotificationData
import io.element.android.libraries.matrix.api.timeline.item.event.OtherMessageType
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.push.api.push.AssistantNodePushHandler
import io.element.android.libraries.sessionstorage.api.SessionStore
import io.element.android.libraries.workmanager.api.di.MetroWorkerFactory
import io.element.android.libraries.workmanager.api.di.WorkerKey
import io.element.android.services.toolbox.api.systemclock.SystemClock
import kotlinx.coroutines.flow.first
import timber.log.Timber
import kotlin.time.Duration.Companion.minutes

@ContributesIntoSet(AppScope::class)
class DefaultAssistantNodePushHandler(
    private val workManager: Lazy<WorkManager>,
    private val wakeTarget: AssistantNodePushTarget,
) : AssistantNodePushHandler {
    override suspend fun enqueueWake(event: NotificationData) {
        val message = event.content as? NotificationContent.MessageLike.RoomMessage ?: return
        val type = message.messageType as? OtherMessageType ?: return
        if (!event.isEncrypted || !type.isAssistantNodeWake) return
        val device = type.body
        val sender = message.senderId.value
        if (wakeTarget.resolve(event.sessionId, event.roomId, sender, device, event.timestamp) == null) return
        val request = OneTimeWorkRequestBuilder<AssistantNodePushWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(
                workDataOf(
                    SESSION to event.sessionId.value,
                    ROOM to event.roomId.value,
                    EVENT to event.eventId.value,
                    SENDER to sender,
                    DEVICE to device,
                    TIMESTAMP to event.timestamp,
                ),
            )
            .build()
        workManager.value.enqueueUniqueWork("assistant-node-push:${event.sessionId.value}:${event.eventId.value}", ExistingWorkPolicy.KEEP, request).await()
        Timber.i("Assistant Node push accepted")
    }
}

@Inject
class AssistantNodePushTarget(
    private val navigation: io.element.android.libraries.preferences.api.store.AssistantNavigation,
    private val preferences: AppPreferencesStore,
    private val nodes: AssistantNodeCoordinator,
    private val clock: SystemClock,
    private val sessionStore: SessionStore,
) {
    suspend fun resolve(
        sessionId: SessionId,
        roomId: RoomId,
        sender: String,
        targetDeviceId: String,
        timestamp: Long,
    ): OpenClawNodeBinding? {
        val now = clock.epochMillis()
        if (timestamp !in (now - 2.minutes.inWholeMilliseconds)..now) return null
        val chat = preferences.getAssistantChatFlow().first() ?: return null
        if (!chat.networkNodeEnabled || chat.sessionId != sessionId || chat.roomId != roomId) return null
        if (sessionStore.getSession(sessionId.value)?.deviceId != targetDeviceId) return null
        val main = navigation.navigation(sessionId).first().main
        return nodes.observeSavedBinding(sessionId, roomId).first()?.takeIf { it.peerUserId == sender && it.matchesMain(main) }
    }
}

@AssistedInject
class AssistantNodePushWorker(
    @ApplicationContext context: Context,
    @Assisted private val params: WorkerParameters,
    private val wakeTarget: AssistantNodePushTarget,
    private val lifecycle: AssistantNodeLifecycle,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val session = params.inputData.getString(SESSION)?.let(::SessionId) ?: return Result.failure()
        val room = params.inputData.getString(ROOM)?.let(::RoomId) ?: return Result.failure()
        val sender = params.inputData.getString(SENDER) ?: return Result.failure()
        val device = params.inputData.getString(DEVICE) ?: return Result.failure()
        val eventId = params.inputData.getString(EVENT) ?: return Result.failure()
        val timestamp = params.inputData.getLong(TIMESTAMP, 0)
        val binding = wakeTarget.resolve(session, room, sender, device, timestamp) ?: return Result.success()
        Timber.i("Assistant Node wake started")
        try {
            lifecycle.holdForWake(id, eventId, binding)
        } finally {
            Timber.i("Assistant Node wake ended")
        }
        return Result.success()
    }

    @ContributesIntoMap(AppScope::class, binding = binding<MetroWorkerFactory.WorkerInstanceFactory<*>>())
    @WorkerKey(AssistantNodePushWorker::class)
    @AssistedFactory
    interface Factory : MetroWorkerFactory.WorkerInstanceFactory<AssistantNodePushWorker>
}

private const val SESSION = "session"
private const val EVENT = "event"
private const val ROOM = "room"
private const val SENDER = "sender"
private const val DEVICE = "device"
private const val TIMESTAMP = "timestamp"

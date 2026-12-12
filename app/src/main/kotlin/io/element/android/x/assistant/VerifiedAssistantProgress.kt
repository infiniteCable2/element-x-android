// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import android.os.SystemClock
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.libraries.di.annotations.AppCoroutineScope
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannelFactory
import io.element.android.libraries.matrix.api.device.MatrixDevicePeer
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantProgressRoute
import io.element.android.libraries.preferences.api.store.AssistantProgressSource
import io.element.android.libraries.preferences.api.store.ProgressEnvelope
import io.element.android.libraries.preferences.api.store.ProgressStop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

internal const val PROGRESS_TYPE = "io.openclaw.progress.v1"

internal const val PROGRESS_TYPE_V2 = "io.openclaw.progress.v2"

internal fun cancelRequest(room: RoomId, stop: ProgressStop) = buildJsonObject {
    put("v", 2)
    put("kind", "cancel")
    put("room_id", room.value)
    put("subscription_id", stop.subscription)
    put("request_event_id", stop.request)
    put("turn_id", stop.turn)
    put("cancel_id", stop.cancelId)
    stop.thread?.let { put("thread_id", it) }
}.toString()

internal fun progressRequest(room: RoomId, subscription: String, subscribe: Boolean, version: Int = 1) = buildJsonObject {
    put("v", version)
    put("kind", if (subscribe) "subscribe" else "unsubscribe")
    put("room_id", room.value)
    put("subscription_id", subscription)
}.toString()

@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class VerifiedAssistantProgress(
    private val directory: AssistantDirectory,
    private val capability: AssistantChatCapability,
    private val clients: MatrixClientProvider,
    private val channels: EncryptedDeviceChannelFactory,
    @AppCoroutineScope private val scope: CoroutineScope,
) : AssistantProgressSource {
    private class Lease(val owner: CoroutineScope, val stream: Flow<ProgressEnvelope>, var readers: Int = 0)
    private class Sender(val subscription: String, val send: suspend (ProgressStop) -> Boolean)
    private val senders = mutableMapOf<AssistantChat, Sender>()
    private val leases = mutableMapOf<AssistantChat, Lease>()

    override fun observe(account: SessionId, room: RoomId): Flow<AssistantProgressRoute?> =
        directory.navigation(account).map { navigation ->
            val chat = navigation.chats[room]?.takeIf { navigation.visible } ?: return@map null
            AssistantChat(
                account, room,
                confirmedAssistantUserId = chat.confirmedAssistantUserId,
                confirmedAssistantDeviceId = chat.confirmedAssistantDeviceId,
            )
        }
            .distinctUntilChanged()
            .map { chat ->
                if (chat?.confirmedAssistantUserId == null || chat.confirmedAssistantDeviceId == null) null
                else AssistantProgressRoute(chat, shared(chat)) { command ->
                    val sender = synchronized(leases) { senders[chat]?.takeIf { it.subscription == command.subscription } }
                    sender?.send?.invoke(command) == true
                }
            }
            .catch { emit(null) }

    // The gateway allows one subscription per device and room. A thread and the main timeline may coexist.
    private fun shared(chat: AssistantChat) = flow {
        val lease = synchronized(leases) {
            leases.getOrPut(chat) {
                val owner = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
                val stream = subscribe(chat).retryWhen { _, attempt ->
                    emit(ProgressEnvelope("", "", disconnected = true))
                    delay(5_000L * (attempt + 1).coerceAtMost(6))
                    true
                }.shareIn(owner, SharingStarted.Lazily, replay = 24)
                Lease(owner, stream)
            }.also { it.readers++ }
        }
        try {
            emitAll(lease.stream)
        } finally {
            synchronized(leases) {
                if (--lease.readers == 0) {
                    // Allow a visible list to hand its subscription to the opened conversation.
                    lease.owner.launch {
                        delay(1_500)
                        synchronized(leases) {
                            if (lease.readers == 0 && leases[chat] === lease) {
                                leases.remove(chat)
                                lease.owner.cancel()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun subscribe(chat: AssistantChat): Flow<ProgressEnvelope> = channelFlow {
        val confirmed = capability.inspect(chat) ?: error("No capability proof")
        if ((!confirmed.progress && !confirmed.progressV2) || !chat.hasSameConfirmedAssistantAs(confirmed.agent.chat)) {
            send(ProgressEnvelope("", "", disconnected = true))
            return@channelFlow
        }
        val client = clients.getOrRestore(chat.sessionId).getOrThrow()
        val user = UserId(checkNotNull(chat.confirmedAssistantUserId))
        val peer = MatrixDevicePeer(user, DeviceId(checkNotNull(chat.confirmedAssistantDeviceId)), requireVerified = true)
        val subscription = UUID.randomUUID().toString().replace("-", "")
        val version = if (confirmed.progressV2) 2 else 1
        val type = if (confirmed.progressV2) PROGRESS_TYPE_V2 else PROGRESS_TYPE
        val channel = channels.create(client, peer, setOf(type))
        // Register before sending. The first snapshot may arrive immediately, even before send returns.
        val receiver = launch(start = CoroutineStart.UNDISPATCHED) {
            channel.messages.collect { message ->
                if (message.eventType == type && channel.isActive && message.contentJson.length <= 20 * 1024) {
                    send(ProgressEnvelope(subscription, message.contentJson, SystemClock.elapsedRealtime(), version))
                }
            }
            error("Progress channel closed")
        }
        try {
            withTimeout(10_000) { channel.awaitReady() }
            if (confirmed.progressV2) {
                val sender = Sender(subscription) { command ->
                    withContext(Dispatchers.IO) {
                        if (client.verifiedAssistantPeer(chat.sessionId, chat.roomId) != user) return@withContext false
                        val current = directory.navigation(chat.sessionId).first()
                        val target = current.chats[chat.roomId]
                        if (!current.visible || target?.confirmedAssistantUserId != chat.confirmedAssistantUserId ||
                            target?.confirmedAssistantDeviceId != chat.confirmedAssistantDeviceId
                        ) return@withContext false
                        val active = synchronized(leases) {
                            senders[chat]?.subscription == subscription && (leases[chat]?.readers ?: 0) > 0
                        }
                        active && receiver.isActive && channel.isActive && channel.send(type, cancelRequest(chat.roomId, command)).isSuccess
                    }
                }
                synchronized(leases) { senders[chat] = sender }
            }
            while (receiver.isActive) {
                withTimeout(10_000) {
                    check(client.verifiedAssistantPeer(chat.sessionId, chat.roomId) == user)
                    channel.send(type, progressRequest(chat.roomId, subscription, true, version)).getOrThrow()
                }
                delay(30_000)
            }
        } finally {
            synchronized(leases) {
                if (senders[chat]?.subscription == subscription) senders.remove(chat)
            }
            // If the device is offline or revoked the server lease expires without further messages.
            withContext(NonCancellable) {
                withTimeoutOrNull(1_500) {
                    if (channel.isActive) channel.send(type, progressRequest(chat.roomId, subscription, false, version))
                }
            }
            receiver.cancel()
        }
    }.flowOn(Dispatchers.IO)
}

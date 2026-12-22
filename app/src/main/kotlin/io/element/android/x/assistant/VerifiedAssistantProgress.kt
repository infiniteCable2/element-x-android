// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import android.os.SystemClock
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.assistant.api.PersonalWork
import io.element.android.features.assistant.api.WorkView
import io.element.android.features.assistant.impl.WorkWindow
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
import io.element.android.libraries.preferences.api.store.AssistantProgressWire
import io.element.android.libraries.preferences.api.store.ProgressEnvelope
import io.element.android.libraries.preferences.api.store.ProgressQuery
import io.element.android.libraries.preferences.api.store.ProgressReply
import io.element.android.libraries.preferences.api.store.ProgressStop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal fun cancelRequest(room: RoomId, stop: ProgressStop) = buildJsonObject {
    put("v", AssistantProgressWire.VERSION)
    put("kind", "cancel")
    put("room_id", room.value)
    put("subscription_id", stop.subscription)
    put("request_event_id", stop.request)
    put("turn_id", stop.turn)
    put("cancel_id", stop.cancelId)
    stop.thread?.let { put("thread_id", it) }
}.toString()

internal fun progressRequest(room: RoomId, subscription: String, subscribe: Boolean) = buildJsonObject {
    put("v", AssistantProgressWire.VERSION)
    put("kind", if (subscribe) "subscribe" else "unsubscribe")
    put("room_id", room.value)
    put("subscription_id", subscription)
}.toString()

internal fun detailsRequest(room: RoomId, subscription: String, query: ProgressQuery) = buildJsonObject {
    put("v", AssistantProgressWire.VERSION)
    put("kind", "details")
    put("room_id", room.value)
    put("subscription_id", subscription)
    put("request_event_id", query.request)
    put("turn_id", query.turn)
    put("phase", query.phase)
    put("step_id", query.step)
    put("detail_id", query.nonce)
    put("offset", query.offset)
    query.thread?.let { put("thread_id", it) }
}.toString()

private class WorkRoute(
    chat: AssistantChat,
    snapshots: Flow<ProgressEnvelope>,
    override val work: Flow<WorkView>,
    details: suspend (ProgressQuery) -> ProgressReply?,
    stop: suspend (ProgressStop) -> Boolean,
) : AssistantProgressRoute(chat, snapshots, details, stop), PersonalWork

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
    private class Lease(val owner: CoroutineScope, val stream: Flow<ProgressEnvelope>, val work: WorkWindow, var readers: Int = 0)
    private class Sender(
        val subscription: String,
        val send: suspend (String) -> Boolean,
        val query: suspend (ProgressQuery) -> ProgressReply?,
    )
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
                else WorkRoute(chat, shared(chat) { it.stream }, shared(chat) { it.work.state }, details = { query ->
                    val sender = synchronized(leases) { senders[chat] }
                    sender?.query?.invoke(query)
                }) { command ->
                    val sender = synchronized(leases) { senders[chat]?.takeIf { it.subscription == command.subscription } }
                    sender?.send?.invoke(cancelRequest(chat.roomId, command)) == true
                }
            }
            .catch { emit(null) }

    // The gateway allows one subscription per device and room. A thread and the main timeline may coexist.
    private fun <T> shared(chat: AssistantChat, select: (Lease) -> Flow<T>) = flow {
        val lease = synchronized(leases) {
            leases.getOrPut(chat) {
                val owner = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
                val work = WorkWindow(chat.roomId.value)
                val stream = subscribe(chat, work).retryWhen { _, attempt ->
                    work.disconnect()
                    emit(ProgressEnvelope("", "", disconnected = true))
                    delay(5_000L * (attempt + 1).coerceAtMost(6))
                    true
                }.shareIn(owner, SharingStarted.Eagerly, replay = 24)
                Lease(owner, stream, work)
            }.also { it.readers++ }
        }
        try {
            emitAll(select(lease))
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

    private fun subscribe(chat: AssistantChat, work: WorkWindow): Flow<ProgressEnvelope> = channelFlow {
        val confirmed = capability.inspect(chat) ?: run {
            work.revoke()
            error("No capability proof")
        }
        if (!confirmed.supportsProgress || !chat.hasSameConfirmedAssistantAs(confirmed.agent.chat)) {
            work.revoke()
            send(ProgressEnvelope("", "", disconnected = true))
            return@channelFlow
        }
        val client = clients.getOrRestore(chat.sessionId).getOrThrow()
        val user = UserId(checkNotNull(chat.confirmedAssistantUserId))
        val peer = MatrixDevicePeer(user, DeviceId(checkNotNull(chat.confirmedAssistantDeviceId)), requireVerified = true)
        val subscription = UUID.randomUUID().toString().replace("-", "")
        val type = AssistantProgressWire.TYPE
        val pending = ConcurrentHashMap<String, CompletableDeferred<ProgressReply?>>()
        val channel = channels.create(client, peer, setOf(type))
        val reload = Channel<Unit>(Channel.CONFLATED)
        // Register before sending. The first snapshot may arrive immediately, even before send returns.
        val receiver = launch(start = CoroutineStart.UNDISPATCHED) {
            channel.messages.collect { message ->
                if (message.eventType == type && channel.isActive && message.contentJson.length <= 20 * 1024) {
                    val raw = message.contentJson
                    if (raw.toByteArray().size > 20 * 1024) return@collect
                    val obj = try {
                        Json.parseToJsonElement(raw) as? JsonObject
                    } catch (_: IllegalArgumentException) {
                        null
                    } ?: return@collect
                    if (obj["v"] != JsonPrimitive(AssistantProgressWire.VERSION) || obj["subscription_id"] != JsonPrimitive(subscription)) return@collect
                    // Never put personal detail replies in the shared replay buffer.
                    when (obj["kind"]) {
                        JsonPrimitive("work_snapshot"), JsonPrimitive("work_change") -> {
                            if (raw.toByteArray().size <= 16 * 1024 && work.receive(obj)) reload.trySend(Unit)
                        }
                        JsonPrimitive("details_result") -> {
                            val nonce = (obj["detail_id"] as? JsonPrimitive)?.content ?: return@collect
                            pending[nonce]?.complete(ProgressReply(subscription, raw))
                        }
                        JsonPrimitive("snapshot"), JsonPrimitive("cancel_result") ->
                            send(ProgressEnvelope(subscription, raw, SystemClock.elapsedRealtime()))
                        else -> Unit
                    }
                }
            }
            error("Progress channel closed")
        }
        try {
            withTimeout(10_000) { channel.awaitReady() }
            suspend fun authorised(): Boolean {
                val current = directory.navigation(chat.sessionId).first()
                val target = current.chats[chat.roomId]
                if (!current.visible || target?.confirmedAssistantUserId != chat.confirmedAssistantUserId ||
                    target?.confirmedAssistantDeviceId != chat.confirmedAssistantDeviceId
                ) return false
                return receiver.isActive && channel.isActive && synchronized(leases) {
                    senders[chat]?.subscription == subscription && (leases[chat]?.readers ?: 0) > 0
                }
            }
            suspend fun transmit(payload: String): Boolean = withContext(Dispatchers.IO) {
                client.verifiedAssistantPeer(chat.sessionId, chat.roomId) == user &&
                    authorised() && channel.send(type, payload).isSuccess
            }
            val sender = Sender(subscription, ::transmit) { query ->
                withContext(Dispatchers.IO) {
                    val reply = CompletableDeferred<ProgressReply?>()
                    if (pending.putIfAbsent(query.nonce, reply) != null) return@withContext null
                    try {
                        if (!transmit(detailsRequest(chat.roomId, subscription, query))) return@withContext null
                        reply.await()?.takeIf { authorised() }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    } finally {
                        pending.remove(query.nonce)
                    }
                }
            }
            synchronized(leases) { senders[chat] = sender }
            // Optional reads never delay the lease renewal or ordinary phase delivery.
            val reader = launch {
                for (signal in reload) {
                    val payload = work.request(subscription)
                    val sent = try {
                        withTimeoutOrNull(8_000) { transmit(payload) } == true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    if (!sent) work.disconnect()
                    delay(2_000)
                }
            }
            try {
                while (receiver.isActive) {
                    withTimeout(10_000) {
                        if (client.verifiedAssistantPeer(chat.sessionId, chat.roomId) != user) {
                            work.revoke()
                            error("Assistant no longer verified")
                        }
                        channel.send(type, progressRequest(chat.roomId, subscription, true)).getOrThrow()
                    }
                    reload.trySend(Unit)
                    delay(15_000)
                    work.expire(subscription)
                    delay(15_000)
                }
            } finally {
                reader.cancel()
            }
        } finally {
            synchronized(leases) {
                if (senders[chat]?.subscription == subscription) senders.remove(chat)
            }
            pending.values.forEach { it.complete(null) }
            // If the device is offline or revoked the server lease expires without further messages.
            withContext(NonCancellable) {
                withTimeoutOrNull(1_500) {
                    if (channel.isActive) channel.send(type, progressRequest(chat.roomId, subscription, false))
                }
            }
            receiver.cancel()
        }
    }.flowOn(Dispatchers.IO)
}

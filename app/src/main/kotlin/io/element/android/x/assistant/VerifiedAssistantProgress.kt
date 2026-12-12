// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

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

internal fun progressRequest(room: RoomId, subscription: String, subscribe: Boolean) = buildJsonObject {
    put("v", 1)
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
                else AssistantProgressRoute(chat, shared(chat))
            }
            .catch { emit(null) }

    // The gateway allows one subscription per device and room. A thread and the main timeline may coexist.
    private fun shared(chat: AssistantChat) = flow {
        val lease = synchronized(leases) {
            leases.getOrPut(chat) {
                val owner = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
                val stream = subscribe(chat).retryWhen { _, attempt ->
                    delay(5_000L * (attempt + 1).coerceAtMost(6))
                    true
                }.shareIn(owner, SharingStarted.Lazily, replay = 0)
                Lease(owner, stream)
            }.also { it.readers++ }
        }
        try {
            emitAll(lease.stream)
        } finally {
            synchronized(leases) {
                if (--lease.readers == 0) {
                    leases.remove(chat)
                    lease.owner.cancel()
                }
            }
        }
    }

    private fun subscribe(chat: AssistantChat): Flow<ProgressEnvelope> = channelFlow {
        val confirmed = capability.inspect(chat) ?: error("No capability proof")
        if (!confirmed.progress || !chat.hasSameConfirmedAssistantAs(confirmed.agent.chat)) return@channelFlow
        val client = clients.getOrRestore(chat.sessionId).getOrThrow()
        val user = UserId(checkNotNull(chat.confirmedAssistantUserId))
        val peer = MatrixDevicePeer(user, DeviceId(checkNotNull(chat.confirmedAssistantDeviceId)), requireVerified = true)
        val subscription = UUID.randomUUID().toString().replace("-", "")
        val channel = channels.create(client, peer, setOf(PROGRESS_TYPE))
        // Register before sending. The first snapshot may arrive immediately, even before send returns.
        val receiver = launch(start = CoroutineStart.UNDISPATCHED) {
            channel.messages.collect { message ->
                if (message.eventType == PROGRESS_TYPE && channel.isActive) send(ProgressEnvelope(subscription, message.contentJson))
            }
            error("Progress channel closed")
        }
        try {
            withTimeout(10_000) { channel.awaitReady() }
            while (receiver.isActive) {
                withTimeout(10_000) {
                    check(client.verifiedAssistantPeer(chat.sessionId, chat.roomId) == user)
                    channel.send(PROGRESS_TYPE, progressRequest(chat.roomId, subscription, true)).getOrThrow()
                }
                delay(30_000)
            }
        } finally {
            // If the device is offline or revoked the server lease expires without further messages.
            withContext(NonCancellable) {
                withTimeoutOrNull(1_500) {
                    if (channel.isActive) channel.send(PROGRESS_TYPE, progressRequest(chat.roomId, subscription, false))
                }
            }
            receiver.cancel()
        }
    }.flowOn(Dispatchers.IO)
}

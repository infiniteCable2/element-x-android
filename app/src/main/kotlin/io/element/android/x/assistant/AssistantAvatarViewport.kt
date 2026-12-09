// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.features.call.api.CallAvatarViewport
import io.element.android.features.call.api.CallAvatarViewports
import io.element.android.libraries.core.extensions.runCatchingExceptions
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannel
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannelFactory
import io.element.android.libraries.matrix.api.device.MatrixDevicePeer
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

private const val MEDIA = "io.openclaw.conversation.media"

@ContributesBinding(AppScope::class)
class AssistantAvatarViewports(
    private val clients: MatrixClientProvider,
    private val channels: EncryptedDeviceChannelFactory,
    private val directory: AssistantDirectory,
    private val preferences: AppPreferencesStore,
) : CallAvatarViewports {
    override suspend fun open(scope: CoroutineScope, account: SessionId, room: RoomId, dot: Boolean): CallAvatarViewport? = withTimeoutOrNull(3_000) {
        runCatchingExceptions {
            val targets = directory.agents(account).first().map { it.chat } + listOfNotNull(preferences.getAndroidAssistantChatFlow().first())
            val devices = targets.filter { it.sessionId == account && it.roomId == room }
                .mapNotNull { chat -> chat.confirmedAssistantDeviceId?.let { chat.confirmedAssistantUserId to it } }.distinct()
            val (user, device) = devices.singleOrNull() ?: return@runCatchingExceptions null
            val client = clients.getOrRestore(account).getOrThrow()
            val peer = client.verifiedAssistantPeer(account, room)?.takeIf { it.value == user } ?: return@runCatchingExceptions null
            val channel = channels.create(client, MatrixDevicePeer(peer, DeviceId(device), requireVerified = true), setOf(MEDIA))
            val viewport = AssistantAvatarViewport(scope, channel, room.value, "${peer.value}:$device:0", dot)
            try {
                channel.awaitReady()
                viewport
            } catch (error: Throwable) {
                viewport.close()
                throw error
            }
        }.getOrNull()
    }
}

/** Only messages from the verified per-device channel reach this single call. */
internal class AssistantAvatarViewport(
    parent: CoroutineScope,
    private val channel: EncryptedDeviceChannel,
    private val room: String,
    override val tileId: String,
    private val dot: Boolean,
) : CallAvatarViewport {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val session = MutableStateFlow<String?>(null)
    private data class Bounds(val width: Int, val height: Int) {
        val visible get() = width > 0 && height > 0
    }

    private val size = MutableStateFlow<Bounds?>(null)
    private val ack = MutableStateFlow(0L)
    private var generation = 0L

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                runCatchingExceptions { channel.messages.collect { if (it.eventType == MEDIA) receive(it.contentJson) } }
            } finally {
                scope.cancel()
            }
        }
        scope.launch {
            combine(session, size) { id, bounds -> id to bounds }.collectLatest { (id, bounds) ->
                if (id == null || bounds == null) return@collectLatest
                if (bounds.visible) delay(150)
                while (channel.isActive) {
                    val seq = ++generation
                    val payload = buildJsonObject {
                        put("version", 1)
                        put("room_id", room)
                        put("talk_session_id", id)
                        put("direction", "output")
                        put("medium", "avatar")
                        put("type", "viewport")
                        put("viewport", buildJsonObject {
                            put("type", "viewport-v1")
                            put("generation", seq)
                            put("available", bounds.visible)
                            if (bounds.visible) {
                                put("presentation", if (dot) "dot" else "full")
                                put("width", bounds.width)
                                put("height", bounds.height)
                            }
                        })
                    }
                    channel.send(MEDIA, payload.toString())
                    if (withTimeoutOrNull(4_000) { ack.first { it == seq } } != null) break
                }
            }
        }
    }

    private fun receive(raw: String) {
        val message = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return
        if (message["version"] != JsonPrimitive(1) || message["room_id"] != JsonPrimitive(room) ||
            message["direction"] != JsonPrimitive("output") || message["medium"] != JsonPrimitive("avatar")
        ) return
        val id = (message["talk_session_id"] as? JsonPrimitive)?.takeIf { it.isString && it.content.length in 1..256 }?.content ?: return
        when (message["type"]) {
            JsonPrimitive("viewport-offer-v1") -> session.compareAndSet(null, id)
            JsonPrimitive("viewport-ack-v1") -> if (id == session.value && generation > 0 &&
                message["generation"] == JsonPrimitive(generation) && validReceipt(message)
            ) ack.value = generation
            else -> Unit
        }
    }

    private fun validReceipt(message: JsonObject): Boolean {
        val visible = size.value?.visible ?: return false
        if (message["available"] != JsonPrimitive(visible)) return false
        if (!visible) return true
        return listOf("width", "height").all { key ->
            val n = (message[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            n != null && n in 1..16384
        }
    }

    override fun layout(width: Int, height: Int) {
        size.value = if (width in 1..16384 && height in 1..16384) Bounds(width, height) else Bounds(0, 0)
    }

    override fun close() = scope.cancel()
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.androidtoolbox.api.OpenClawNodeBindingStore
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.assistant.impl.InvitationVerificationRequired
import io.element.android.libraries.core.extensions.runCatchingExceptions
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannelFactory
import io.element.android.libraries.matrix.api.device.MatrixDevicePeer
import io.element.android.libraries.matrix.api.encryption.identity.IdentityState
import io.element.android.libraries.matrix.api.exception.isNetworkError
import io.element.android.libraries.matrix.api.room.CurrentUserMembership
import io.element.android.libraries.matrix.api.room.RoomInfo
import io.element.android.libraries.matrix.api.room.RoomMember
import io.element.android.libraries.matrix.api.room.RoomMembershipState
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantProgressWire
import io.element.android.libraries.sessionstorage.api.SessionStore
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/** Confirms a chat without starting a call or adding it to the Node's trust store. */
@Inject
@SingleIn(AppScope::class)
class AssistantChatCapability(
    private val clients: MatrixClientProvider,
    private val sessions: SessionStore,
    private val channels: EncryptedDeviceChannelFactory,
    private val bindings: OpenClawNodeBindingStore,
) {
    private val stateHttp = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    suspend fun confirm(target: AssistantChat): AssistantChat? = identify(target)?.chat

    internal data class Capabilities(val agent: ConfirmedAgent, val orderedInput: Boolean, val supportsProgress: Boolean)

    internal suspend fun identify(target: AssistantChat): ConfirmedAgent? = inspect(target)?.agent

    internal suspend fun identifyInvited(invitation: OperatorTarget): ConfirmedAgent? = withTimeoutOrNull(12.seconds) {
        val chat = AssistantChat(invitation.account, invitation.room)
        runCatchingExceptions { request(chat, invitation)?.agent }.getOrNull()
    }

    internal suspend fun inspect(target: AssistantChat): Capabilities? = withTimeoutOrNull(12.seconds) {
        runCatchingExceptions { request(target) }.getOrNull()
    }

    private suspend fun request(target: AssistantChat, invitation: OperatorTarget? = null): Capabilities? {
        val client = clients.getOrRestore(target.sessionId).getOrNull() ?: return null
        val peer = client.verifiedAssistantPeer(target.sessionId, target.roomId, invitation?.peer) ?: return null
        val invitedDevice = invitation?.device
        val bound = bindings.load().getOrThrow()?.takeIf {
            it.sessionId == target.sessionId.value && it.roomId == target.roomId.value && it.peerUserId == peer.value
        }
        // An existing binding cannot be replaced by an invitation. The encrypted
        // capability exchange still needs a verified peer and a fresh room proof.
        if (bound != null && invitedDevice != null && bound.peerDeviceId != invitedDevice.value) return null
        val device = (bound?.peerDeviceId ?: invitedDevice?.value ?: roomDeviceHint(target, peer))?.toAssistantDeviceId() ?: return null
        val channel = channels.create(client, MatrixDevicePeer(peer, device, requireVerified = true), setOf(AssistantCapabilityEvent.TYPE))
        val requestId = UUID.randomUUID().toString().replace("-", "")
        val response = coroutineScope {
            val answer = async(start = CoroutineStart.UNDISPATCHED) {
                channel.messages.first { AssistantCapabilityEvent.isResponse(it.contentJson, target.roomId, requestId) }
            }
            try {
                channel.awaitReady()
                channel.send(AssistantCapabilityEvent.TYPE, AssistantCapabilityEvent.request(target.roomId, requestId)).getOrThrow()
                answer.await()
            } finally {
                answer.cancel()
            }
        }
        if (response.eventType != AssistantCapabilityEvent.TYPE || client.verifiedAssistantPeer(target.sessionId, target.roomId, peer) != peer) return null
        val agentId = AssistantCapabilityEvent.agentId(response.contentJson)
        val chat = target.copy(confirmedAssistantUserId = peer.value, confirmedAssistantDeviceId = device.value)
        return Capabilities(
            agent = ConfirmedAgent(chat, agentId),
            supportsProgress = agentId != null && AssistantCapabilityEvent.supportsProgress(response.contentJson),
            orderedInput = agentId != null && AssistantCapabilityEvent.supportsOrderedInput(response.contentJson),
        )
    }

    private suspend fun roomDeviceHint(target: AssistantChat, peer: UserId): String? {
        val session = sessions.getSession(target.sessionId.value)?.takeIf { it.isTokenValid } ?: return null
        val base = session.homeserverUrl.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
        } ?: return null
        val url = base.newBuilder()
            .addPathSegments("_matrix/client/v3/rooms")
            .addPathSegment(target.roomId.value)
            .addPathSegment("state")
            .addPathSegment(AssistantCapabilityEvent.TYPE)
            .addPathSegment(peer.value)
            .addQueryParameter("format", "event")
            .build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer ${session.accessToken}").build()
        return withContext(Dispatchers.IO) {
            stateHttp.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val source = response.body.source()
                if (source.request(4_097)) return@use null
                AssistantCapabilityEvent.deviceHint(source.readUtf8(), peer)
            }
        }
    }
}

internal suspend fun MatrixClient.verifiedAssistantPeer(session: SessionId, roomId: RoomId, expected: UserId? = null): UserId? =
    verifiedAssistantMember(session, roomId, expected = expected)?.userId

internal suspend fun MatrixClient.verifiedAssistantMember(
    session: SessionId,
    roomId: RoomId,
    propagateNetworkFailure: Boolean = false,
    expected: UserId? = null,
): RoomMember? =
    directAssistantMember(session, roomId, propagateNetworkFailure, expected)?.takeIf { it.second == IdentityState.Verified }?.first

internal suspend fun MatrixClient.checkInvitationPeer(target: OperatorTarget) {
    check(sessionId == target.account)
    val (_, identity) = checkNotNull(directAssistantMember(target.account, target.room, false, target.peer))
    if (identity == IdentityState.Pinned) {
        throw InvitationVerificationRequired(target, deviceId)
    }
    check(identity == IdentityState.Verified)
}

private suspend fun MatrixClient.directAssistantMember(
    session: SessionId,
    roomId: RoomId,
    propagateNetworkFailure: Boolean,
    expected: UserId?,
): Pair<RoomMember, IdentityState>? {
    if (expected != null && sessionId != session) return null
    val room = getRoom(roomId) ?: return null
    return room.use {
        fun isAllowed(info: RoomInfo) =
            info.currentUserMembership == CurrentUserMembership.JOINED && info.isDirect &&
                info.isEncrypted == true && info.joinedMembersCount == 2L
        if (!isAllowed(it.info())) return@use null
        val peer = it.getDirectRoomMember()?.takeIf { member -> member.userId != session && member.membership == RoomMembershipState.JOIN }
            ?: return@use null
        if (expected != null && peer.userId != expected) return@use null
        val identity = encryptionService.getUserIdentity(peer.userId, fallbackToServer = true).getOrElse { error ->
            if (propagateNetworkFailure && (error is java.io.IOException || error.isNetworkError())) throw error
            return@use null
        }
        if (identity != IdentityState.Verified && identity != IdentityState.Pinned) return@use null
        val latest = it.getDirectRoomMember()
        latest?.takeIf { member -> member.userId == peer.userId && member.membership == RoomMembershipState.JOIN && isAllowed(it.info()) }?.let { member -> member to identity }
    }
}

internal object AssistantCapabilityEvent {
    const val TYPE = "io.openclaw.assistant.capability.v1"

    fun request(room: RoomId, requestId: String): String = buildJsonObject {
        put("v", 1)
        put("kind", "request")
        put("room_id", room.value)
        put("request_id", requestId)
    }.toString()

    fun isResponse(json: String, room: RoomId, requestId: String): Boolean {
        val event = parse(json) ?: return false
        return event["v"] == JsonPrimitive(1) && event["kind"] == JsonPrimitive("response") &&
            event["room_id"] == JsonPrimitive(room.value) && event["request_id"] == JsonPrimitive(requestId) &&
            event["assistant"] == JsonPrimitive(true) && ("agent_id" !in event || agentId(json) != null)
    }

    fun supportsProgress(json: String): Boolean = parse(json)?.get(AssistantProgressWire.CAPABILITY) == JsonPrimitive(true)

    fun supportsOrderedInput(json: String): Boolean = parse(json)?.get("ordered_input_v1") == JsonPrimitive(true)

    fun agentId(json: String): String? =
        (parse(json)?.get("agent_id") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}")) }

    fun deviceHint(json: String, peer: UserId): String? {
        val event = parse(json) ?: return null
        // Older Matrix servers may return content only. A hint is never a capability proof.
        val content = if ("content" in event) {
            if (event["sender"] != JsonPrimitive(peer.value) || event["state_key"] != JsonPrimitive(peer.value) ||
                event["type"] != JsonPrimitive(TYPE)
            ) return null
            event["content"] as? JsonObject ?: return null
        } else {
            event
        }
        if (content["v"] != JsonPrimitive(1)) return null
        return (content["device_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.toAssistantDeviceId() != null }
    }

    private fun parse(json: String): JsonObject? = json.takeIf { it.length <= 4_096 }?.let {
        runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
    }
}

private fun String.toAssistantDeviceId(): DeviceId? =
    takeIf { it.isNotBlank() && it != "*" && it.length <= 255 && it.none { char -> char.isWhitespace() || char.isISOControl() } }?.let(::DeviceId)

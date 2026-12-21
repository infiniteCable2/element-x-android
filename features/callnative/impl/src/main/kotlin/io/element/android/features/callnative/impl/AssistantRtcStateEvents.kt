/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.callnative.impl

import io.element.android.call.api.ElementCallData
import io.element.android.features.callnative.api.MatrixRtcApplicationEvents
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.matrix.rtc.FfiEventIn
import org.matrix.rtc.FfiToDeviceMessageIn
import timber.log.Timber

/** Matches the same peer identity as the active native call roster. */
data class AssistantVoicePeer(val userId: String, val deviceId: String, val memberId: String)

data class AssistantVoicePresentation(
    val readyPeers: Set<AssistantVoicePeer> = emptySet(),
    val talkStates: Map<AssistantVoicePeer, TalkSessionState> = emptyMap(),
    val audioOutputs: Map<AssistantVoicePeer, AssistantVoiceAudioOutput> = emptyMap(),
)

data class AssistantVoiceAudioOutput(val peer: AssistantVoicePeer, val available: Boolean = true, val changing: Boolean = false)

interface AssistantVoiceAttempt : AutoCloseable {
    val readyPeers: StateFlow<Set<AssistantVoicePeer>>
    val transcript: StateFlow<AssistantVoiceTranscript>
    val talkStates: StateFlow<Map<AssistantVoicePeer, TalkSessionState>>
    val presentation: StateFlow<AssistantVoicePresentation>
    val openingAudio: AssistantVoiceOpeningAudio? get() = null
    suspend fun toggleAudioOutput(peer: AssistantVoicePeer)
}

data class AssistantVoiceCaption(val sequence: Long, val role: Role, val text: String, val provisional: Boolean = false) {
    enum class Role { User, Assistant }
}

data class AssistantVoiceTranscript(val captions: List<AssistantVoiceCaption> = emptyList(), val spokenSequence: Long? = null)

/**
 * Adds the Assistant Voice presentation marker to the native default-room membership.
 * Element Call currently uses the pre-sticky Room State format; keep everything else in its
 * existing join/renew/leave flow. The marker grants no permission to use the remote agent.
 */
internal class AssistantRtcStateEvents(
    private val userId: String,
    private val activeCallData: () -> ElementCallData? = { null },
    private val nowMs: () -> ULong = { System.currentTimeMillis().toULong() },
) : MatrixRtcApplicationEvents {
    override val toDeviceEventTypes = setOf(CAPTION_TYPE, PREVIEW_TYPE, TALK_TYPE, ASSISTANT_MEDIA_EVENT_TYPE)
    private var current: Attempt? = null

    @Volatile
    internal var videoCall: ElementCallData? = null

    @Synchronized
    fun begin(
        roomId: String,
        peerId: String,
        peerDeviceId: String? = null,
        requestOpeningAudio: Boolean = false,
        callData: ElementCallData? = null,
        avatarViewport: Boolean = false,
        requestInputPreview: Boolean = false,
        sendMedia: suspend (AssistantVoicePeer, String) -> Boolean = { _, _ -> false },
    ): AssistantVoiceAttempt? {
        if (current != null) return null
        return Attempt(
            roomId, peerId, peerDeviceId, requestOpeningAudio && !peerDeviceId.isNullOrBlank(),
            callData, avatarViewport, requestInputPreview, sendMedia,
        ).also { current = it }
    }

    @Synchronized
    fun ownsCall(callData: ElementCallData?): Boolean = callData != null && current?.callData === callData

    @Synchronized
    override fun outgoing(roomId: String, eventType: String, stateKey: String, deviceId: String, contentJson: String): String {
        val video = videoCall
        if (video != null && video.roomId.value == roomId && activeCallData() === video &&
            eventType.isCallMemberType() && isDefaultStateKey(stateKey, userId, deviceId)
        ) {
            val content = parseObject(contentJson) ?: return contentJson
            if (!content.isDefaultCall() || content.string("device_id") != deviceId) return contentJson
            return JsonObject(content + ("io.openclaw.avatar.viewport.v1" to JsonPrimitive(true))).toString()
        }
        val attempt = current?.takeIf { it.roomId == roomId } ?: return contentJson
        if (!eventType.isCallMemberType() || !isDefaultStateKey(stateKey, userId, deviceId)) return contentJson
        if (attempt.callData != null && activeCallData() !== attempt.callData) return contentJson
        val content = parseObject(contentJson) ?: return contentJson
        // A leave is an empty object. Only decorate our actual default-slot join and renewals.
        if (!content.isDefaultCall() || content.string("device_id") != deviceId) return contentJson

        val caller = AssistantVoicePeer(userId, deviceId, content.memberId(userId, deviceId))
        if (attempt.caller != caller) {
            attempt.caller = caller
            attempt.mutableReadyPeers.value = emptySet()
            attempt.captionDevices = emptySet()
            attempt.updateCaptionSessions(emptyMap(), resetCaptions = true)
            attempt.talk.clear()
            attempt.updateAudioOffers(emptyMap())
            attempt.updateOpeningOffer(null)
            attempt.publishPresentation()
        }
        val marker = buildJsonObject {
            (content[NAMESPACE] as? JsonObject)?.forEach { (key, value) ->
                if (key != "opening_audio" && key != "input_preview") put(key, value)
            }
            put("version", VERSION)
            put("purpose", PURPOSE)
            put("request_id", attempt.requestId)
            put("captions", true)
            if (attempt.requestInputPreview) put("input_preview", true)
            put("talk_events", true)
            put("audio_output_control", true)
            if (attempt.requestOpeningAudio) put("opening_audio", true)
        }
        return buildJsonObject {
            content.forEach { (key, value) -> put(key, value) }
            put(NAMESPACE, marker)
            if (attempt.avatarViewport) put("io.openclaw.avatar.viewport.v1", true)
        }.toString()
    }

    @Synchronized
    override fun received(roomId: String, eventType: String, events: List<FfiEventIn>) {
        val attempt = current?.takeIf { it.roomId == roomId && eventType.isCallMemberType() } ?: return
        val caller = attempt.caller ?: return
        val now = nowMs()
        // The SDK supplies the complete current state set, so a leave replaces readiness.
        val ready = events.mapNotNull { event ->
            if (event.sender != attempt.peerId) return@mapNotNull null
            val content = parseObject(event.contentJson) ?: return@mapNotNull null
            val deviceId = content.string("device_id")?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            if (attempt.peerDeviceId != null && deviceId != attempt.peerDeviceId) return@mapNotNull null
            if (!isDefaultStateKey(event.stateKey, event.sender, deviceId) || !content.isDefaultCall()) return@mapNotNull null
            val created = content.unsigned("created_ts")?.coerceAtMost(event.originServerTs) ?: event.originServerTs
            val expires = content.unsigned("expires") ?: DEFAULT_EXPIRES_MS
            if (now >= created && now - created >= expires) return@mapNotNull null

            val marker = content[NAMESPACE] as? JsonObject ?: return@mapNotNull null
            if (marker["version"] != JsonPrimitive(VERSION) ||
                marker.string("purpose") != PURPOSE ||
                marker.string("request_id") != attempt.requestId ||
                marker.string("state") != "ready"
            ) {
                return@mapNotNull null
            }
            val replyTo = marker["caller"] as? JsonObject ?: return@mapNotNull null
            if (replyTo.string("user_id") != caller.userId ||
                replyTo.string("device_id") != caller.deviceId ||
                replyTo.string("member_id") != caller.memberId
            ) {
                return@mapNotNull null
            }
            val talkSession = marker.string("talk_session_id")?.takeIf { it.isNotEmpty() }
                ?.takeIf { marker["talk_events"] == JsonPrimitive(true) }
            ReadyPeer(
                AssistantVoicePeer(event.sender, deviceId, content.memberId(event.sender, deviceId)),
                marker["captions"] == JsonPrimitive(true),
                talkSession,
                marker["audio_output_control"] == JsonPrimitive(true),
                marker["opening_audio"] == JsonPrimitive(true),
                attempt.requestInputPreview && marker["input_preview"] == JsonPrimitive(true),
            )
        }
        val captionDevices = ready.filter { (_, offersCaptions, _) -> offersCaptions }.mapTo(mutableSetOf()) { (peer, _, _) -> peer.deviceId }
        val lostCaptionDevice = !captionDevices.containsAll(attempt.captionDevices)
        attempt.captionDevices = captionDevices
        attempt.updateCaptionSessions(ready.mapNotNull { (peer, captions, session) ->
            session?.takeIf { captions }?.let { peer.deviceId to it }
        }.toMap(), resetCaptions = lostCaptionDevice)
        val preview = ready.singleOrNull()?.takeIf { it.captions && it.preview }
        attempt.preview.bind(preview?.talkSessionId?.let { preview.peer.deviceId to it })
        attempt.talk.updateOffers(
            ready.mapNotNull { (peer, _, session) -> session?.let { peer to it } }.toMap(),
        )
        attempt.updateAudioOffers(ready.mapNotNull { (peer, captions, session, audioControl) ->
            session?.takeIf { captions && audioControl }?.let { peer to it }
        }.toMap())
        val opening = ready.filter(ReadyPeer::offersOpeningAudio).singleOrNull()
        attempt.updateOpeningOffer(
            opening?.talkSessionId?.let { AssistantOpeningAudioOffer(opening.peer, it) },
        )
        attempt.mutableReadyPeers.value = ready.mapTo(mutableSetOf(), ReadyPeer::peer)
        attempt.publishPresentation()
        attempt.publishCaptions()
    }

    @Synchronized
    override fun receivedToDevice(event: FfiToDeviceMessageIn, senderVerified: Boolean) {
        val attempt = current?.takeIf { it.caller != null && it.peerId == event.sender } ?: return
        if (event.eventType !in toDeviceEventTypes) return
        if (event.eventType == TALK_TYPE) attempt.talkReceived++
        if (!event.encryption.encrypted || event.encryption.senderConfirmed != true) return
        val deviceId = event.encryption.senderDeviceId ?: return
        if (attempt.peerDeviceId != null && deviceId != attempt.peerDeviceId) return
        if (event.eventType == TALK_TYPE) attempt.talkFromPeer++
        if (event.contentJson.length > MAX_CAPTION_JSON) return
        val payload = parseObject(event.contentJson) ?: return
        if (payload["version"] != JsonPrimitive(VERSION) ||
            payload.string("room_id") != attempt.roomId || payload.string("request_id") != attempt.requestId
        ) {
            return
        }
        if (event.eventType == PREVIEW_TYPE) {
            if (attempt.preview.update(deviceId, payload)) attempt.publishCaptions()
            return
        }
        if (event.eventType == TALK_TYPE) {
            attempt.talkEnvelopes++
            val talk = (payload["event"] as? JsonObject)?.parseTalkEvent() ?: return
            if (talk.activity != null) attempt.validActivities++
            attempt.talk.receive(deviceId, talk)
            attempt.publishPresentation()
            return
        }
        if (event.eventType == ASSISTANT_MEDIA_EVENT_TYPE) {
            if (payload.string("type") == "caption_progress") {
                attempt.receiveCaptionProgress(deviceId, payload)
            } else if (payload["direction"] == JsonPrimitive("input")) {
                if (senderVerified) attempt.receiveOpeningAudio(deviceId, payload)
            } else {
                attempt.receiveAudioOutput(deviceId, payload)
            }
            return
        }
        if (attempt.readyPeers.value.any { it.deviceId == deviceId } && deviceId !in attempt.captionDevices) return
        val sequence = payload.captionSequence("seq") ?: return
        val role = when (payload.string("role")) {
            "user" -> AssistantVoiceCaption.Role.User
            "assistant" -> AssistantVoiceCaption.Role.Assistant
            else -> return
        }
        val caption = payload.string("text")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_CAPTION_CHARS } ?: return
        val finalPreview = payload.takeIf { role == AssistantVoiceCaption.Role.User && "input_rev" in payload }
        attempt.addCaption(deviceId, AssistantVoiceCaption(sequence, role, caption), finalPreview)
    }

    @Synchronized
    private fun end(attempt: Attempt) {
        if (current !== attempt) return
        current = null
        Timber.tag("AssistantTalk").i(
            "Talk totals: offer=%s received=%d peer=%d envelope=%d activity=%d presented=%s",
            attempt.offered, attempt.talkReceived, attempt.talkFromPeer, attempt.talkEnvelopes,
            attempt.validActivities, attempt.presented,
        )
        attempt.mutableReadyPeers.value = emptySet()
        attempt.updateCaptionSessions(emptyMap(), resetCaptions = true)
        attempt.talk.clear()
        attempt.updateAudioOffers(emptyMap())
        attempt.updateOpeningOffer(null)
        attempt.publishPresentation()
    }

    private data class ReadyPeer(
        val peer: AssistantVoicePeer,
        val captions: Boolean,
        val talkSessionId: String?,
        val audioControl: Boolean,
        val offersOpeningAudio: Boolean,
        val preview: Boolean,
    )

    private data class AudioChange(val sessionId: String, val generation: Long, val available: Boolean)

    private data class PendingCaption(val deviceId: String, val caption: AssistantVoiceCaption, val finalPreview: JsonObject?)

    private data class ScopedCaption(val deviceId: String, val talkSessionId: String?, val caption: AssistantVoiceCaption)

    private inner class Attempt(
        val roomId: String,
        val peerId: String,
        val peerDeviceId: String?,
        val requestOpeningAudio: Boolean,
        val callData: ElementCallData?,
        val avatarViewport: Boolean,
        val requestInputPreview: Boolean,
        private val sendMedia: suspend (AssistantVoicePeer, String) -> Boolean,
    ) : AssistantVoiceAttempt {
        val requestId: String = UUID.randomUUID().toString()
        var caller: AssistantVoicePeer? = null
        val mutableReadyPeers = MutableStateFlow<Set<AssistantVoicePeer>>(emptySet())
        override val readyPeers = mutableReadyPeers.asStateFlow()
        // Aggregate only. Never log participants, session keys, utterances, or payloads.
        var offered = false
        var talkReceived = 0
        var talkFromPeer = 0
        var talkEnvelopes = 0
        var validActivities = 0
        var presented = false
        val talk = AssistantTalkEvents()
        override val talkStates = talk.states
        private val mutablePresentation = MutableStateFlow(AssistantVoicePresentation())
        override val presentation = mutablePresentation.asStateFlow()
        private var audioOffers: Map<AssistantVoicePeer, String> = emptyMap()
        private var audioGeneration = 0L
        private val audioOutputs = mutableMapOf<AssistantVoicePeer, AssistantVoiceAudioOutput>()
        private val audioChanges = mutableMapOf<AssistantVoicePeer, AudioChange>()
        private val mutableOpeningState = MutableStateFlow<AssistantOpeningAudioState?>(null)
        private var expectedOpeningHandoff: AssistantOpeningAudioHandoff? = null
        override val openingAudio: AssistantVoiceOpeningAudio? = if (requestOpeningAudio) {
            object : AssistantVoiceOpeningAudio {
                override val state = mutableOpeningState.asStateFlow()

                override suspend fun send(offer: AssistantOpeningAudioOffer, command: AssistantOpeningAudioCommand): Boolean {
                    val payload = synchronized(this@AssistantRtcStateEvents) {
                        val selected = mutableOpeningState.value?.takeIf { current === this@Attempt && it.offer == offer } ?: return false
                        val json = AssistantOpeningAudioEvent.request(roomId, requestId, selected, command) ?: return false
                        when (command) {
                            is AssistantOpeningAudioCommand.Live -> expectedOpeningHandoff = AssistantOpeningAudioHandoff.Live(command.startSample)
                            AssistantOpeningAudioCommand.Discard -> expectedOpeningHandoff = AssistantOpeningAudioHandoff.Discarded
                            else -> Unit
                        }
                        json
                    }
                    return sendMedia(offer.peer, payload)
                }
            }
        } else {
            null
        }

        fun updateOpeningOffer(offer: AssistantOpeningAudioOffer?) {
            val next = offer?.takeIf { requestOpeningAudio }
            if (mutableOpeningState.value?.offer != next) {
                expectedOpeningHandoff = null
                mutableOpeningState.value = next?.let { AssistantOpeningAudioState(it) }
            }
        }

        fun receiveOpeningAudio(deviceId: String, payload: JsonObject) {
            val previous = mutableOpeningState.value ?: return
            val next = AssistantOpeningAudioEvent.receive(previous, deviceId, payload)
            if (next.handoff == null || next.handoff == expectedOpeningHandoff) {
                mutableOpeningState.value = next
            }
        }

        fun publishPresentation() {
            if (talkStates.value.isNotEmpty()) offered = true
            if (!presented && talkStates.value.values.any { it.activity != null }) {
                presented = true
                Timber.tag("AssistantTalk").i("First activity bound to the current session")
            }
            mutablePresentation.value = AssistantVoicePresentation(readyPeers.value, talkStates.value, audioOutputs.toMap())
        }

        fun updateAudioOffers(offers: Map<AssistantVoicePeer, String>) {
            val retained = offers.filter { (peer, session) -> audioOffers[peer] == session }.keys
            audioChanges.keys.retainAll(retained)
            audioOutputs.keys.retainAll(retained)
            offers.keys.forEach { audioOutputs.getOrPut(it) { AssistantVoiceAudioOutput(it) } }
            audioOffers = offers
        }

        override suspend fun toggleAudioOutput(peer: AssistantVoicePeer) {
            val change = synchronized(this@AssistantRtcStateEvents) {
                if (current !== this) return
                val sessionId = audioOffers[peer] ?: return
                val state = audioOutputs[peer]?.takeUnless { it.changing } ?: return
                val next = AudioChange(sessionId, ++audioGeneration, !state.available)
                audioChanges[peer] = next
                audioOutputs[peer] = state.copy(changing = true)
                publishPresentation()
                next
            }
            try {
                withTimeoutOrNull(5_000) {
                    val payload = buildJsonObject {
                        put("version", VERSION)
                        put("room_id", roomId)
                        put("request_id", requestId)
                        put("talk_session_id", change.sessionId)
                        put("type", "availability")
                        put("direction", "output")
                        put("medium", "audio")
                        put("generation", change.generation)
                        put("available", change.available)
                    }
                    if (sendMedia(peer, payload.toString())) {
                        presentation.first { it.audioOutputs[peer]?.changing != true }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // A transport failure leaves the last confirmed output state visible.
            } finally {
                synchronized(this@AssistantRtcStateEvents) {
                    if (audioChanges[peer] == change) {
                        audioOutputs.computeIfPresent(peer) { _, state -> state.copy(changing = false) }
                        publishPresentation()
                    }
                }
            }
        }

        fun receiveAudioOutput(deviceId: String, payload: JsonObject) {
            if (payload.string("type") != "applied" || payload.string("direction") != "output" || payload.string("medium") != "audio") return
            val sessionId = payload.string("talk_session_id") ?: return
            val peer = audioOffers.entries.singleOrNull { (peer, session) -> peer.deviceId == deviceId && session == sessionId }?.key ?: return
            val expected = audioChanges[peer] ?: return
            if (payload["generation"] != JsonPrimitive(expected.generation) || payload["available"] != JsonPrimitive(expected.available)) return
            audioChanges.remove(peer)
            audioOutputs[peer] = AssistantVoiceAudioOutput(peer, expected.available)
            if (!expected.available) {
                pendingProgress.removeAll { it.first == deviceId }
                if (spokenCaption?.first == deviceId) {
                    spokenCaption = null
                    publishCaptions()
                }
            }
            publishPresentation()
        }
        var captionDevices: Set<String> = emptySet()
        private val mutableTranscript = MutableStateFlow(AssistantVoiceTranscript())
        override val transcript = mutableTranscript.asStateFlow()
        val preview = InputPreview()
        private var captionSessions: Map<String, String> = emptyMap()
        private val publishedCaptions = sortedMapOf<Long, ScopedCaption>()
        private val pendingProgress = ArrayDeque<Pair<String, Long>>()
        private var spokenCaption: Pair<String, Long>? = null
        private var lastSpokenSequence = 0L

        // The membership update and the first Olm message can reach sync in either order.
        private val pending = ArrayDeque<PendingCaption>()

        fun addCaption(deviceId: String, caption: AssistantVoiceCaption, finalPreview: JsonObject?) {
            if (pending.size == MAX_CAPTIONS) pending.removeFirst()
            pending.addLast(PendingCaption(deviceId, caption, finalPreview))
            publishCaptions()
        }

        fun updateCaptionSessions(sessions: Map<String, String>, resetCaptions: Boolean) {
            if (resetCaptions) {
                clearCaptions()
            } else {
                pendingProgress.removeAll { (device, _) -> sessions[device] != captionSessions[device] }
                if (spokenCaption?.first?.let { sessions[it] != captionSessions[it] } == true) spokenCaption = null
            }
            captionSessions = sessions
        }

        fun receiveCaptionProgress(deviceId: String, payload: JsonObject) {
            if (payload.string("direction") != "output" || payload.string("medium") != "audio") return
            val session = captionSessions[deviceId] ?: return
            if (payload.string("talk_session_id") != session || audioOutputs.any { it.key.deviceId == deviceId && !it.value.available }) return
            val sequence = payload.captionSequence("caption_seq") ?: return
            if (sequence <= lastSpokenSequence || (deviceId to sequence) in pendingProgress) return
            if (pendingProgress.size == MAX_PENDING_PROGRESS) pendingProgress.removeFirst()
            pendingProgress.addLast(deviceId to sequence)
            publishCaptions()
        }

        fun publishCaptions() {
            pending.removeAll { (deviceId, caption, finalPreview) ->
                if (deviceId !in captionDevices) return@removeAll readyPeers.value.any { it.deviceId == deviceId }
                if (caption.sequence in publishedCaptions) return@removeAll true
                if (finalPreview != null && !preview.finish(deviceId, finalPreview)) return@removeAll true
                publishedCaptions.putIfAbsent(caption.sequence, ScopedCaption(deviceId, captionSessions[deviceId], caption))
                true
            }
            while (publishedCaptions.size > MAX_CAPTIONS) publishedCaptions.remove(publishedCaptions.firstKey())
            pendingProgress.removeAll { (deviceId, sequence) ->
                val (sender, session, caption) = publishedCaptions[sequence] ?: return@removeAll false
                if (sender == deviceId && session != null && session == captionSessions[deviceId] &&
                    caption.role == AssistantVoiceCaption.Role.Assistant && sequence > lastSpokenSequence
                ) {
                    lastSpokenSequence = sequence
                    spokenCaption = deviceId to sequence
                }
                true
            }
            val sequence = spokenCaption?.second?.takeIf { it in publishedCaptions }
            val rows = publishedCaptions.values.map { it.caption } + listOfNotNull(preview.line)
            mutableTranscript.value = AssistantVoiceTranscript(rows, sequence)
        }

        private fun clearCaptions() {
            preview.bind(null)
            pending.clear()
            publishedCaptions.clear()
            pendingProgress.clear()
            spokenCaption = null
            lastSpokenSequence = 0L
            mutableTranscript.value = AssistantVoiceTranscript()
        }

        override fun close() = end(this)
    }
}

private const val NAMESPACE = "io.openclaw.conversation"
private const val VERSION = 1
private const val PURPOSE = "assistant-voice"
private const val DEFAULT_EXPIRES_MS = 14_400_000uL
private const val CAPTION_TYPE = "$NAMESPACE.caption"
// Only the confirmed session may replace this temporary line. A final caption and removal
// of its draft are published in one StateFlow update. Audio progress only indexes final rows.
private class InputPreview {
    private var source: Pair<String, String>? = null
    private var current: String? = null
    private val revisions = linkedMapOf<Pair<String, String>, Long>()
    // A newer utterance can overtake the final caption of the previous one.
    private enum class End { Superseded, Closed }
    private val ended = linkedMapOf<Pair<Pair<String, String>, String>, End>()
    var line: AssistantVoiceCaption? = null
        private set

    fun bind(next: Pair<String, String>?) {
        if (source != next) {
            current = null
            line = null
            source = next
        }
    }

    private fun retire(key: Pair<String, String>, id: String, reason: End) {
        ended[key to id] = reason
        if (ended.size > MAX_CAPTIONS) ended.remove(ended.keys.first())
        if (current == id) {
            current = null
            line = null
        }
    }

    private fun accept(device: String, data: JsonObject, final: Boolean): Boolean {
        val key = source ?: return false
        if (device != key.first || data.string("session_id") != key.second) return false
        val id = data.string("utterance_id")?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return false
        val rev = data.captionSequence(if (final) "input_rev" else "rev") ?: return false
        val previous = revisions[key] ?: 0L
        val end = ended[key to id]
        if (end == End.Closed || (!final && (rev <= previous || end != null))) return false
        if (rev > previous) {
            revisions.remove(key)
            revisions[key] = rev
            if (revisions.size > 64) revisions.remove(revisions.keys.first())
        }
        if (final || data.string("state") == "clear") {
            retire(key, id, End.Closed)
        } else {
            current?.takeIf { it != id }?.let { retire(key, it, End.Superseded) }
            current = id
            line = AssistantVoiceCaption(-1, AssistantVoiceCaption.Role.User, data.string("text").orEmpty().trim(), provisional = true)
        }
        return true
    }

    fun finish(device: String, data: JsonObject) = accept(device, data, final = true)

    fun update(device: String, data: JsonObject): Boolean {
        when (data.string("state")) {
            "partial" -> if (data.string("text")?.let { it.isNotBlank() && it.length <= MAX_CAPTION_CHARS } != true) return false
            "clear" -> if ("text" in data) return false
            else -> return false
        }
        return accept(device, data, final = false)
    }
}

private const val PREVIEW_TYPE = "$NAMESPACE.input_preview"
private const val TALK_TYPE = "$NAMESPACE.talk"
internal const val ASSISTANT_MEDIA_EVENT_TYPE = "$NAMESPACE.media"
private const val MAX_CAPTIONS = 128
private const val MAX_PENDING_PROGRESS = 32
private const val MAX_CAPTION_CHARS = 2_048
private const val MAX_CAPTION_JSON = 16_384

private fun String.isCallMemberType(): Boolean = this == "org.matrix.msc3401.call.member" || this == "m.call.member"

private fun isDefaultStateKey(stateKey: String?, userId: String, deviceId: String): Boolean =
    stateKey?.removePrefix("_") == "${userId}_${deviceId}_m.call"

private fun JsonObject.isDefaultCall(): Boolean =
    string("application") == "m.call" && string("call_id") == "" && string("scope") == "m.room"

private fun JsonObject.memberId(userId: String, deviceId: String): String =
    string("membershipID")?.takeIf(String::isNotEmpty) ?: "$userId:$deviceId"

private fun JsonObject.string(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.unsigned(key: String): ULong? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toULongOrNull()

private fun JsonObject.captionSequence(key: String): Long? = unsigned(key)?.takeIf { it in 1uL..Long.MAX_VALUE.toULong() }?.toLong()

private fun parseObject(contentJson: String): JsonObject? = try {
    Json.parseToJsonElement(contentJson) as? JsonObject
} catch (_: SerializationException) {
    null
}

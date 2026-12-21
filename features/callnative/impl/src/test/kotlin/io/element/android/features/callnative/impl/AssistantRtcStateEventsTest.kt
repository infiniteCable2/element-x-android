/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.callnative.impl

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.ElementCallData
import io.element.android.call.api.rtc.MatrixRtcCallIntent
import io.element.android.call.api.rtc.id.RoomId
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Test
import org.matrix.rtc.FfiEventEncryption
import org.matrix.rtc.FfiEventIn
import org.matrix.rtc.FfiToDeviceMessageIn
import java.util.UUID

class AssistantRtcStateEventsTest {
    private val events = AssistantRtcStateEvents(CALLER) { NOW }

    @Test
    fun `viewport marker follows prepared channel on own join but never leave`() {
        val key = "_" + CALLER + "_" + CALLER_DEVICE + "_m.call"
        for (capable in listOf(false, true)) {
            checkNotNull(events.begin(ROOM, PEER, avatarViewport = capable)).use {
                val join = Json.parseToJsonElement(events.outgoing(ROOM, MEMBER_TYPE, key, CALLER_DEVICE, JOIN)).jsonObject
                assertThat(join["io.openclaw.avatar.viewport.v1"]?.toString()).isEqualTo(if (capable) "true" else null)
                assertThat(events.outgoing(ROOM, MEMBER_TYPE, key, CALLER_DEVICE, "{}")).isEqualTo("{}")
            }
        }
    }

    @Test
    fun `a pending assistant request does not mark a different call in the same room`() {
        val assistantCall = ElementCallData(roomId = RoomId(ROOM), intent = MatrixRtcCallIntent.AUDIO, isDm = true, isStartingCall = true)
        var activeCall = assistantCall.copy()
        val state = AssistantRtcStateEvents(CALLER, activeCallData = { activeCall }) { NOW }
        val stateKey = "_${CALLER}_${CALLER_DEVICE}_m.call"

        checkNotNull(state.begin(ROOM, PEER, callData = assistantCall)).use {
            assertThat(state.outgoing(ROOM, MEMBER_TYPE, stateKey, CALLER_DEVICE, JOIN)).isEqualTo(JOIN)
            activeCall = assistantCall
            val marked = Json.parseToJsonElement(state.outgoing(ROOM, MEMBER_TYPE, stateKey, CALLER_DEVICE, JOIN)).jsonObject
            assertThat(marked[NAMESPACE]?.jsonObject?.get("purpose")?.jsonPrimitive?.content).isEqualTo("assistant-voice")
        }
    }

    @Test
    fun `speaker preference belongs only to the active assistant call instance`() {
        val call = ElementCallData(roomId = RoomId(ROOM), intent = MatrixRtcCallIntent.AUDIO, isDm = true, isStartingCall = true)
        val redial = call.copy()
        val attempt = checkNotNull(events.begin(ROOM, PEER, callData = call))

        assertThat(events.ownsCall(call)).isTrue()
        assertThat(events.ownsCall(redial)).isFalse()
        assertThat(events.ownsCall(null)).isFalse()
        attempt.close()
        assertThat(events.ownsCall(call)).isFalse()

        checkNotNull(events.begin(ROOM, PEER, callData = redial)).use {
            assertThat(events.ownsCall(redial)).isTrue()
            assertThat(events.ownsCall(call)).isFalse()
        }
    }

    @Test
    fun `only the assistant join and renewals carry a request ID`() {
        assertThat(outgoing()).isEqualTo(JOIN)
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        assertThat(outgoing(room = OTHER_ROOM)).isEqualTo(JOIN)
        assertThat(outgoing(content = "{}")).isEqualTo("{}")
        val join = Json.parseToJsonElement(outgoing()).jsonObject
        val marker = join.getValue(NAMESPACE).jsonObject
        val request = marker.getValue("request_id").jsonPrimitive.content
        assertThat(UUID.fromString(request).version()).isEqualTo(4)
        assertThat(marker["captions"]).isEqualTo(JsonPrimitive(true))
        assertThat(marker["talk_events"]).isEqualTo(JsonPrimitive(true))
        assertThat(marker["audio_output_control"]).isEqualTo(JsonPrimitive(true))
        assertThat(marker["opening_audio"]).isNull()
        assertThat(marker["existing"]?.jsonPrimitive?.content).isEqualTo("preserved")
        assertThat(JsonObject(join - NAMESPACE)).isEqualTo(JsonObject(Json.parseToJsonElement(JOIN).jsonObject - NAMESPACE))
        assertThat(requestId()).isEqualTo(request)
        attempt.close()
        assertThat(outgoing()).isEqualTo(JOIN)
    }

    @Test
    fun `opening audio waits for a verified device reply and accepts only the exact handoff`() = runTest {
        val sent = mutableListOf<JsonObject>()
        val attempt = checkNotNull(events.begin(ROOM, PEER, PEER_DEVICE, requestOpeningAudio = true) { peer, json ->
            assertThat(peer.deviceId).isEqualTo(PEER_DEVICE)
            sent += Json.parseToJsonElement(json).jsonObject
            true
        })
        val id = requestId()
        val marker = Json.parseToJsonElement(outgoing()).jsonObject.getValue(NAMESPACE).jsonObject
        assertThat(marker["opening_audio"]).isEqualTo(JsonPrimitive(true))
        val media = checkNotNull(attempt.openingAudio)
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersTalk = "session", offersOpeningAudio = true)))
        val offer = checkNotNull(media.state.value).offer
        val append = AssistantOpeningAudioCommand.Append(0, 480, ByteArray(960))
        assertThat(media.send(offer, append)).isFalse()
        assertThat(media.send(offer, AssistantOpeningAudioCommand.Probe)).isTrue()
        assertThat(sent.single()["pcm"]).isNull()

        val ready = openingReply(id, "opening_ready")
        events.receivedToDevice(ready)
        events.receivedToDevice(ready.copy(encryption = ready.encryption.copy(senderConfirmed = false)), senderVerified = true)
        events.receivedToDevice(ready.copy(encryption = ready.encryption.copy(senderDeviceId = "UNKNOWN")), senderVerified = true)
        events.receivedToDevice(openingReply(id, "opening_ready", session = "stale-session"), senderVerified = true)
        assertThat(media.state.value?.verified).isFalse()
        events.receivedToDevice(ready, senderVerified = true)
        assertThat(media.state.value?.verified).isTrue()

        assertThat(media.send(offer, append)).isTrue()
        assertThat(sent.last()["start_sample"]).isEqualTo(JsonPrimitive(0))
        assertThat(sent.last()["end_sample"]).isEqualTo(JsonPrimitive(480))
        assertThat(sent.last()["pcm"]?.jsonPrimitive?.content).isEqualTo("A".repeat(1_280))
        events.receivedToDevice(openingReply(id, "opening_ack", sample = 480), senderVerified = true)
        events.receivedToDevice(openingReply(id, "opening_ack", sample = 120), senderVerified = true)
        assertThat(media.state.value?.acknowledgedSample).isEqualTo(480L)
        val applied = openingReply(id, "opening_live_applied", sampleKey = "live_start_sample", sample = 480)
        events.receivedToDevice(applied, senderVerified = true)
        assertThat(media.state.value?.handoff).isNull()
        assertThat(media.send(offer, AssistantOpeningAudioCommand.Live(480))).isTrue()
        events.receivedToDevice(applied, senderVerified = true)
        assertThat(media.state.value?.handoff).isEqualTo(AssistantOpeningAudioHandoff.Live(480))
        attempt.close()
        assertThat(media.send(offer, AssistantOpeningAudioCommand.Probe)).isFalse()
    }

    @Test
    fun `sender retries a lost batch and switches once after the accepted boundary`() = runTest {
        val outcome = relayOpeningBatch(acknowledgeAppend = true, acknowledgeLive = true)
        assertThat(outcome.result).isEqualTo(AssistantOpeningAudioResult.Transferred)
        assertThat(outcome.released).isFalse()
        assertThat(outcome.sent).containsExactly("opening_probe", "opening_append", "opening_append", "opening_live").inOrder()
    }

    @Test
    fun `sender discards an unconfirmed prefix before the handoff deadline`() = runTest {
        val outcome = relayOpeningBatch(acknowledgeAppend = false, acknowledgeLive = false)
        assertThat(outcome.result).isEqualTo(AssistantOpeningAudioResult.LiveOnly)
        assertThat(outcome.released).isTrue()
        assertThat(outcome.sent).contains("opening_append")
        assertThat(outcome.sent.last()).isEqualTo("opening_discard")
        assertThat(outcome.sent).doesNotContain("opening_live")
    }

    @Test
    fun `sender cannot discard after requesting the live boundary`() = runTest {
        val outcome = relayOpeningBatch(acknowledgeAppend = true, acknowledgeLive = false)
        assertThat(outcome.result).isEqualTo(AssistantOpeningAudioResult.Failed)
        assertThat(outcome.released).isFalse()
        assertThat(outcome.sent).contains("opening_live")
        assertThat(outcome.sent).doesNotContain("opening_discard")
    }

    private suspend fun relayOpeningBatch(acknowledgeAppend: Boolean, acknowledgeLive: Boolean): OpeningRelayOutcome {
        val sent = mutableListOf<String>()
        var released = false
        val attempt = checkNotNull(events.begin(ROOM, PEER, PEER_DEVICE, requestOpeningAudio = true) { _, json ->
            val payload = Json.parseToJsonElement(json).jsonObject
            val type = payload.getValue("type").jsonPrimitive.content
            val id = payload.getValue("request_id").jsonPrimitive.content
            sent += type
            when (type) {
                "opening_probe" -> events.receivedToDevice(openingReply(id, "opening_ready"), senderVerified = true)
                "opening_append" -> if (acknowledgeAppend && sent.count { it == "opening_append" } == 2) {
                    events.receivedToDevice(openingReply(id, "opening_ack", sample = 480), senderVerified = true)
                }
                "opening_live" -> if (acknowledgeLive) events.receivedToDevice(
                    openingReply(id, "opening_live_applied", sampleKey = "live_start_sample", sample = 480),
                    senderVerified = true,
                )
                "opening_discard" -> {
                    assertThat(released).isFalse()
                    events.receivedToDevice(openingReply(id, "opening_discard_applied"), senderVerified = true)
                }
            }
            true
        })
        events.received(ROOM, MEMBER_TYPE, listOf(reply(requestId(), offersTalk = "session", offersOpeningAudio = true)))
        val capture = object : AssistantOpeningCapture {
            private var issued = false
            private var acknowledged = false
            private var switched = false
            private var sealed = false
            override val status = AssistantOpeningCapture.Status.Buffering
            override fun nextBatch() = if (issued) null else retryBatch(0).also {
                assertThat(sealed).isTrue()
                issued = true
            }
            override fun retryBatch(startSample: Long) = AssistantOpeningAudioCommand.Append(startSample, 480, ByteArray(960))
            override fun acknowledge(endSample: Long): Boolean {
                acknowledged = endSample == 480L
                return acknowledged
            }
            override fun sealOpeningAudio() {
                assertThat(sent.first()).isEqualTo("opening_probe")
                sealed = true
            }
            override fun startLiveIfCaughtUp() = if (acknowledged && !switched) 480L.also { switched = true } else null
            override fun discardOpeningAudio() {
                assertThat(sent.last()).isEqualTo("opening_discard")
                released = true
            }
        }
        try {
            val result = AssistantOpeningAudioSender.run(attempt, capture)
            return OpeningRelayOutcome(result, released, sent.toList())
        } finally {
            attempt.close()
        }
    }

    private data class OpeningRelayOutcome(val result: AssistantOpeningAudioResult, val released: Boolean, val sent: List<String>)

    @Test
    fun `sender reports live-only only after the verified peer confirms discarding the prefix`() = runTest {
        val sent = mutableListOf<String>()
        val attempt = checkNotNull(events.begin(ROOM, PEER, PEER_DEVICE, requestOpeningAudio = true) { _, json ->
            val payload = Json.parseToJsonElement(json).jsonObject
            val type = payload.getValue("type").jsonPrimitive.content
            val id = payload.getValue("request_id").jsonPrimitive.content
            sent += type
            when (type) {
                "opening_probe" -> events.receivedToDevice(openingReply(id, "opening_ready"), senderVerified = true)
                "opening_discard" -> if (sent.count { it == "opening_discard" } == 2) {
                    events.receivedToDevice(openingReply(id, "opening_discard_applied"), senderVerified = true)
                }
            }
            true
        })
        events.received(ROOM, MEMBER_TYPE, listOf(reply(requestId(), offersTalk = "session", offersOpeningAudio = true)))
        var released = false
        val capture = object : AssistantOpeningCapture {
            override val status = AssistantOpeningCapture.Status.DiscardRequired
            override fun nextBatch() = error("discarded prefix must not send audio")
            override fun retryBatch(startSample: Long) = error("discarded prefix must not retry audio")
            override fun acknowledge(endSample: Long) = error("discarded prefix has no audio acknowledgement")
            override fun sealOpeningAudio() = error("discarded prefix cannot be sealed")
            override fun startLiveIfCaughtUp() = error("discarded prefix cannot be transferred")
            override fun discardOpeningAudio() {
                assertThat(sent.count { it == "opening_discard" }).isEqualTo(2)
                released = true
            }
        }
        assertThat(AssistantOpeningAudioSender.run(attempt, capture)).isEqualTo(AssistantOpeningAudioResult.LiveOnly)
        assertThat(released).isTrue()
        assertThat(sent).containsExactly("opening_probe", "opening_discard", "opening_discard").inOrder()
        attempt.close()
    }

    @Test
    fun `assistant output changes only on the matching encrypted acknowledgement`() = runTest {
        val requests = Channel<Pair<AssistantVoicePeer, JsonObject>>(Channel.UNLIMITED)
        val attempt = checkNotNull(events.begin(ROOM, PEER) { peer, json ->
            requests.send(peer to Json.parseToJsonElement(json).jsonObject)
            true
        })
        val id = requestId()
        val peer = AssistantVoicePeer(PEER, PEER_DEVICE, "$PEER:$PEER_DEVICE")
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersCaptions = true, offersTalk = "session")))
        attempt.toggleAudioOutput(peer)
        assertThat(requests.tryReceive().isSuccess).isFalse()

        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersCaptions = true, offersTalk = "session", offersAudioOutput = true)))
        assertThat(attempt.presentation.value.audioOutputs[peer]?.available).isTrue()
        events.receivedToDevice(caption(id, 1, "assistant", "Text before audio is muted."))
        events.receivedToDevice(captionProgress(id, 1, session = "session"))
        assertThat(attempt.transcript.value.spokenSequence).isEqualTo(1L)
        val mute = launch { attempt.toggleAudioOutput(peer) }
        val (target, request) = requests.receive()
        assertThat(target).isEqualTo(peer)
        assertThat(request.getValue("talk_session_id")).isEqualTo(JsonPrimitive("session"))
        assertThat(request.getValue("type")).isEqualTo(JsonPrimitive("availability"))
        assertThat(request.getValue("available")).isEqualTo(JsonPrimitive(false))
        assertThat(attempt.presentation.value.audioOutputs[peer]?.changing).isTrue()
        val acknowledgement = audioApplied(request)
        events.receivedToDevice(acknowledgement.copy(encryption = acknowledgement.encryption.copy(senderConfirmed = false)))
        events.receivedToDevice(audioApplied(JsonObject(request + ("talk_session_id" to JsonPrimitive("other")))))
        assertThat(attempt.presentation.value.audioOutputs[peer]?.available).isTrue()
        events.receivedToDevice(acknowledgement)
        mute.join()
        assertThat(attempt.presentation.value.audioOutputs[peer]).isEqualTo(AssistantVoiceAudioOutput(peer, available = false))

        assertThat(attempt.transcript.value.spokenSequence).isNull()
        events.receivedToDevice(caption(id, 2, "assistant", "Text continues while muted."))
        events.receivedToDevice(captionProgress(id, 2, session = "session"))
        assertThat(attempt.transcript.value.captions).hasSize(2)
        assertThat(attempt.transcript.value.spokenSequence).isNull()
        val unmute = launch { attempt.toggleAudioOutput(peer) }
        val (_, nextRequest) = requests.receive()
        assertThat(nextRequest.getValue("available")).isEqualTo(JsonPrimitive(true))
        val muteGeneration = request.getValue("generation").jsonPrimitive.long
        assertThat(nextRequest.getValue("generation").jsonPrimitive.long).isGreaterThan(muteGeneration)
        events.receivedToDevice(acknowledgement)
        assertThat(attempt.presentation.value.audioOutputs[peer]?.changing).isTrue()
        events.receivedToDevice(audioApplied(nextRequest))
        unmute.join()
        assertThat(attempt.presentation.value.audioOutputs[peer]).isEqualTo(AssistantVoiceAudioOutput(peer))
        events.receivedToDevice(captionProgress(id, 1, session = "session"))
        assertThat(attempt.transcript.value.spokenSequence).isNull()
        events.received(ROOM, MEMBER_TYPE, emptyList())
        assertThat(attempt.presentation.value.audioOutputs).isEmpty()
    }

    @Test
    fun `only a current matching ready reply from the expected peer is exposed to the roster`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        fun deliver(event: FfiEventIn, room: String = ROOM) = events.received(room, MEMBER_TYPE, listOf(event))

        deliver(reply(id), room = OTHER_ROOM)
        assertThat(attempt.readyPeers.value).isEmpty()
        listOf(
            reply(id, state = "preparing"),
            reply(id, sender = "@someone:example.org"),
            reply(id, callerDevice = "OTHER"),
            reply(id, callerMember = "old-membership"),
            reply(id, callId = "other-slot"),
            reply(id, origin = 1uL),
        ).forEach {
            deliver(it)
            assertThat(attempt.readyPeers.value).isEmpty()
        }

        deliver(reply(id))
        assertThat(attempt.readyPeers.value).containsExactly(AssistantVoicePeer(PEER, PEER_DEVICE, "$PEER:$PEER_DEVICE"))
        events.received(ROOM, MEMBER_TYPE, emptyList())
        assertThat(attempt.readyPeers.value).isEmpty()
    }

    @Test
    fun `a new invocation ignores the previous ready even on the same device`() {
        val previous = checkNotNull(events.begin(ROOM, PEER))
        val oldId = requestId()
        previous.close()
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val currentId = requestId()
        assertThat(currentId).isNotEqualTo(oldId)
        events.received(ROOM, MEMBER_TYPE, listOf(reply(oldId)))
        assertThat(attempt.readyPeers.value).isEmpty()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(currentId)))
        assertThat(attempt.readyPeers.value).isNotEmpty()
    }

    @Test
    fun `encrypted captions can arrive before ready and appear once in spoken order`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        val answer = caption(id, 2, "assistant", "A simple soup.")
        events.receivedToDevice(answer)
        assertThat(attempt.transcript.value.captions).isEmpty()

        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersCaptions = true)))
        events.receivedToDevice(caption(id, 1, "user", "What should I cook?"))
        events.receivedToDevice(answer)
        assertThat(attempt.transcript.value.captions).containsExactly(
            AssistantVoiceCaption(1, AssistantVoiceCaption.Role.User, "What should I cook?"),
            AssistantVoiceCaption(2, AssistantVoiceCaption.Role.Assistant, "A simple soup."),
        ).inOrder()
        attempt.close()
        assertThat(attempt.transcript.value.captions).isEmpty()
    }

    @Test
    fun `available assistant text is independent of audio and a matching handoff only advances its cue`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersCaptions = true, offersTalk = "caption-session")))
        events.receivedToDevice(caption(id, 1, "assistant", "The first visible sentence."))
        events.receivedToDevice(caption(id, 2, "user", "The question."))
        val captions = attempt.transcript.value.captions
        assertThat(captions.map { it.sequence }).containsExactly(1L, 2L).inOrder()
        assertThat(attempt.transcript.value.spokenSequence).isNull()

        events.receivedToDevice(captionProgress(id, 2))
        assertThat(attempt.transcript.value.spokenSequence).isNull()
        events.receivedToDevice(captionProgress(id, 1))
        assertThat(attempt.transcript.value).isEqualTo(AssistantVoiceTranscript(captions, 1L))

        events.receivedToDevice(captionProgress(id, 3))
        assertThat(attempt.transcript.value.spokenSequence).isEqualTo(1L)
        events.receivedToDevice(caption(id, 3, "assistant", "The next visible sentence."))
        assertThat(attempt.transcript.value.spokenSequence).isEqualTo(3L)
        events.receivedToDevice(captionProgress(id, 1))
        assertThat(attempt.transcript.value.spokenSequence).isEqualTo(3L)
    }

    @Test
    fun `a caption handoff cannot cross the offered talk session or answering device`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        val ready = reply(id, offersCaptions = true, offersTalk = "caption-session")
        events.received(ROOM, MEMBER_TYPE, listOf(ready))
        events.receivedToDevice(caption(id, 1, "assistant", "A visible sentence."))
        val valid = captionProgress(id, 1)
        listOf(
            captionProgress(id, 1, session = "old-session"),
            captionProgress("old-request", 1),
            valid.copy(encryption = valid.encryption.copy(senderDeviceId = "OTHERDEVICE")),
            valid.copy(encryption = valid.encryption.copy(senderConfirmed = false)),
        ).forEach(events::receivedToDevice)
        assertThat(attempt.transcript.value.spokenSequence).isNull()
        assertThat(attempt.transcript.value.captions).hasSize(1)

        events.receivedToDevice(valid)
        assertThat(attempt.transcript.value.spokenSequence).isEqualTo(1L)
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersCaptions = true, offersTalk = "new-session")))
        events.receivedToDevice(valid)
        events.receivedToDevice(captionProgress(id, 1, session = "new-session"))
        assertThat(attempt.transcript.value.spokenSequence).isNull()
        assertThat(attempt.transcript.value.captions).hasSize(1)
        events.receivedToDevice(caption(id, 2, "assistant", "Text from the new Talk session."))
        events.receivedToDevice(captionProgress(id, 2, session = "new-session"))
        assertThat(attempt.transcript.value.spokenSequence).isEqualTo(2L)
    }

    @Test
    fun `captions are scoped to the current room request and encrypted answering device`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersCaptions = true)))
        val text = "Not a caption for this call"
        val valid = caption(id, 1, "assistant", text)
        listOf(
            valid.copy(sender = "@someone:example.org"),
            valid.copy(encryption = valid.encryption.copy(senderDeviceId = "OTHERDEVICE")),
            valid.copy(encryption = valid.encryption.copy(senderConfirmed = false)),
            valid.copy(encryption = FfiEventEncryption(encrypted = false, senderDeviceId = null, senderConfirmed = null)),
            caption("prior-request", 1, "assistant", text),
            caption(id, 1, "assistant", text, room = OTHER_ROOM),
        ).forEach(events::receivedToDevice)
        assertThat(attempt.transcript.value.captions).isEmpty()
    }

    @Test
    fun `audio ready alone does not enable captions and a withdrawn offer clears them`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id)))
        events.receivedToDevice(caption(id, 1, "assistant", "Hello"))
        assertThat(attempt.readyPeers.value).isNotEmpty()
        assertThat(attempt.transcript.value.captions).isEmpty()

        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersCaptions = true)))
        assertThat(attempt.transcript.value.captions).isEmpty()
        events.receivedToDevice(caption(id, 2, "assistant", "Text offered"))
        assertThat(attempt.transcript.value.captions).hasSize(1)
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersCaptions = false)))
        assertThat(attempt.readyPeers.value).isNotEmpty()
        assertThat(attempt.transcript.value.captions).isEmpty()
    }

    @Test
    fun `talk activity waits for the exact ready device session and explicit offer`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        events.receivedToDevice(talk(id, talkActivityEvent(2)))
        assertThat(attempt.talkStates.value).isEmpty()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersTalk = "talk-session")))
        assertThat(attempt.talkStates.value.values.single().activity?.input?.phase).isEqualTo(TalkActivity.InputPhase.SPEECH)
        assertThat(attempt.presentation.value.readyPeers).isEqualTo(attempt.readyPeers.value)
        assertThat(attempt.presentation.value.talkStates).isEqualTo(attempt.talkStates.value)
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id)))
        assertThat(attempt.talkStates.value).isEmpty()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersTalk = "talk-session")))
        assertThat(attempt.talkStates.value.values.single().activity).isNull()
        events.receivedToDevice(talk(id, talkActivityEvent(2)))
        assertThat(attempt.talkStates.value.values.single().activity).isNull()
        events.receivedToDevice(talk(id, talkActivityEvent(100)))
        assertThat(attempt.talkStates.value.values.single().sequence).isEqualTo(100)
        assertThat(attempt.talkStates.value.values.single().activity).isNotNull()
        events.received(ROOM, MEMBER_TYPE, emptyList())
        assertThat(attempt.presentation.value).isEqualTo(AssistantVoicePresentation())
    }

    @Test
    fun `talk buffers activity while an audio ready device is still publishing its first offer`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id)))
        events.receivedToDevice(talk(id, talkActivityEvent(5)))
        assertThat(attempt.readyPeers.value).isNotEmpty()
        assertThat(attempt.talkStates.value).isEmpty()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersTalk = "talk-session")))
        assertThat(attempt.talkStates.value.values.single().sequence).isEqualTo(5)
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id)))
        events.receivedToDevice(talk(id, talkActivityEvent(6)))
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersTalk = "talk-session")))
        assertThat(attempt.talkStates.value.values.single().activity).isNull()
    }

    @Test
    fun `talk rejects unauthenticated devices other sessions and old invocation envelopes`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersTalk = "talk-session")))
        val valid = talk(id, talkActivityEvent(1))
        val anotherSession = JsonObject(talkActivityEvent(1) + ("sessionId" to JsonPrimitive("other-session")))
        listOf(
            valid.copy(sender = "@other:example.org"),
            valid.copy(encryption = valid.encryption.copy(senderDeviceId = "OTHER")),
            valid.copy(encryption = valid.encryption.copy(senderDeviceId = null)),
            valid.copy(encryption = valid.encryption.copy(senderConfirmed = false)),
            valid.copy(encryption = valid.encryption.copy(encrypted = false)),
            talk("old-request", talkActivityEvent(1)),
            talk(id, talkActivityEvent(1), room = OTHER_ROOM),
            talk(id, anotherSession),
        ).forEach(events::receivedToDevice)
        assertThat(attempt.talkStates.value.values.single().activity).isNull()
        events.receivedToDevice(valid)
        assertThat(attempt.talkStates.value.values.single().activity).isNotNull()
        attempt.close()
        assertThat(attempt.talkStates.value).isEmpty()
        val next = checkNotNull(events.begin(ROOM, PEER))
        val nextId = requestId()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(nextId, offersTalk = "talk-session")))
        events.receivedToDevice(valid)
        assertThat(next.talkStates.value.values.single().activity).isNull()
    }

    @Test
    fun `talk coalesces pre ready activity and deduplicates IDs independently of sequence gaps`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        for (seq in 1L..200L) events.receivedToDevice(talk(id, talkActivityEvent(seq)))
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersTalk = "talk-session")))
        assertThat(attempt.talkStates.value.values.single().sequence).isEqualTo(200)
        val duplicateId = JsonObject(talkActivityEvent(200) + ("seq" to JsonPrimitive(300)))
        events.receivedToDevice(talk(id, duplicateId))
        assertThat(attempt.talkStates.value.values.single().sequence).isEqualTo(200)
        val invalidPayload = JsonObject(talkActivityEvent(400) + ("payload" to JsonPrimitive("unsupported")))
        events.receivedToDevice(talk(id, invalidPayload))
        assertThat(attempt.talkStates.value.values.single().activity).isNotNull()
        assertThat(attempt.talkStates.value.values.single().sequence).isEqualTo(200)
    }

    @Test
    fun `readiness and talk status are published together through withdrawal`() = runTest {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        attempt.presentation.test {
            assertThat(awaitItem()).isEqualTo(AssistantVoicePresentation())
            events.receivedToDevice(talk(id, talkActivityEvent(1)))
            expectNoEvents()
            events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersTalk = "talk-session")))
            val ready = awaitItem()
            assertThat(ready.readyPeers).isNotEmpty()
            assertThat(ready.talkStates.values.single().activity).isNotNull()
            expectNoEvents()
            events.received(ROOM, MEMBER_TYPE, listOf(reply(id)))
            val withdrawn = awaitItem()
            assertThat(withdrawn.readyPeers).isNotEmpty()
            assertThat(withdrawn.talkStates).isEmpty()
            expectNoEvents()
            events.received(ROOM, MEMBER_TYPE, emptyList())
            assertThat(awaitItem()).isEqualTo(AssistantVoicePresentation())
            expectNoEvents()
        }
    }


    @Test
    fun `a successor may arrive before its offer but a withdrawn session is not replayed`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER))
        val id = requestId()
        fun offer(session: String) = events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersTalk = session)))
        fun emit(seq: Int, session: String) {
            events.receivedToDevice(talk(id, JsonObject(talkActivityEvent(seq.toLong()) + ("sessionId" to JsonPrimitive(session)))))
        }
        offer("one")
        emit(1, "one")
        emit(2, "two")
        assertThat(attempt.talkStates.value.values.single().sequence).isEqualTo(1)
        offer("two")
        assertThat(attempt.talkStates.value.values.single().sequence).isEqualTo(2)
        events.received(ROOM, MEMBER_TYPE, emptyList())
        emit(3, "two")
        offer("two")
        assertThat(attempt.talkStates.value.values.single().activity).isNull()
        emit(4, "two")
        assertThat(attempt.talkStates.value.values.single().activity).isNotNull()
    }

    @Test
    fun `previews replace one line and never resurrect a finished or withdrawn utterance`() {
        val attempt = checkNotNull(events.begin(ROOM, PEER, PEER_DEVICE, requestInputPreview = true))
        val id = requestId()
        fun publish(
            seq: Int,
            text: String?,
            utterance: String = "u",
            session: String = "live",
            final: Boolean = false,
            number: Int = 1,
        ) {
            val payload = buildJsonObject {
                put("version", 1)
                put("request_id", id)
                put("room_id", ROOM)
                put("session_id", session)
                put("utterance_id", utterance)
                if (final) {
                    put("seq", number)
                    put("role", "user")
                    put("input_rev", seq)
                } else {
                    put("state", if (text == null) "clear" else "partial")
                    put("rev", seq)
                }
                if (text != null) put("text", text)
            }
            events.receivedToDevice(FfiToDeviceMessageIn(
                sender = PEER,
                eventType = if (final) "$NAMESPACE.caption" else "$NAMESPACE.input_preview",
                contentJson = payload.toString(),
                encryption = FfiEventEncryption(encrypted = true, senderDeviceId = PEER_DEVICE, senderConfirmed = true),
            ))
        }
        fun rows() = attempt.transcript.value.captions
        publish(1, "hidden")
        assertThat(rows()).isEmpty()
        events.received(ROOM, MEMBER_TYPE, listOf(reply(id, offersCaptions = true, offersTalk = "live", preview = true)))
        publish(1, "Ich")
        publish(2, "Ich komme")
        publish(1, "late")
        publish(3, "wrong", session = "other")
        publish(3, "x".repeat(2049))
        assertThat(rows().single().text).isEqualTo("Ich komme")
        assertThat(rows().single().provisional).isTrue()
        publish(3, "Ich komme morgen.", final = true)
        publish(4, "late")
        assertThat(rows().single().provisional).isFalse()
        assertThat(rows().single().text).isEqualTo("Ich komme morgen.")
        publish(5, "Noch", "b")
        assertThat(rows()).hasSize(2)
        publish(6, null, "b")
        assertThat(rows()).hasSize(1)
        publish(7, "Discarded", "b", final = true, number = 2)
        publish(8, "Duplicate", "u", final = true, number = 3)
        assertThat(rows()).hasSize(1)
        publish(9, "Noch", "c")
        publish(11, "Ende", "d")
        publish(10, "Noch einmal.", "c", final = true, number = 4)
        assertThat(rows().map { it.text }).containsExactly("Ich komme morgen.", "Noch einmal.", "Ende").inOrder()
        assertThat(rows().last().provisional).isTrue()
        events.received(ROOM, MEMBER_TYPE, emptyList())
        assertThat(rows()).isEmpty()
    }

    @Test
    fun ordinaryVideoAdvertisesOnlyAvatarForThePreparedMembership() {
        val data = ElementCallData(RoomId(ROOM), MatrixRtcCallIntent.VIDEO, true, true)
        var active = data
        val video = AssistantRtcStateEvents(CALLER, activeCallData = { active })
        video.videoCall = data
        fun decorate(body: String) = video.outgoing(ROOM, MEMBER_TYPE, "_" + CALLER + "_" + CALLER_DEVICE + "_m.call", CALLER_DEVICE, body)
        val join = Json.parseToJsonElement(decorate(JOIN)).jsonObject
        assertThat(join["io.openclaw.avatar.viewport.v1"]).isEqualTo(JsonPrimitive(true))
        val original = Json.parseToJsonElement(JOIN).jsonObject
        assertThat(join[NAMESPACE]).isEqualTo(original[NAMESPACE])
        val ordinary = JsonObject(original - NAMESPACE).toString()
        assertThat(Json.parseToJsonElement(decorate(ordinary)).jsonObject.containsKey(NAMESPACE)).isFalse()
        assertThat(decorate("{}")).isEqualTo("{}")
        active = data.copy()
        assertThat(decorate(JOIN)).isEqualTo(JOIN)
    }

    private fun requestId() = Json.parseToJsonElement(outgoing()).jsonObject.getValue(NAMESPACE)
        .jsonObject.getValue("request_id").jsonPrimitive.content

    private fun outgoing(room: String = ROOM, content: String = JOIN): String =
        events.outgoing(room, MEMBER_TYPE, "_${CALLER}_${CALLER_DEVICE}_m.call", CALLER_DEVICE, content)

    private fun caption(request: String, sequence: Long, role: String, text: String, room: String = ROOM) = FfiToDeviceMessageIn(
        sender = PEER,
        eventType = "$NAMESPACE.caption",
        contentJson = """{"version":1,"room_id":"$room","request_id":"$request","seq":$sequence,"role":"$role","text":"$text"}""",
        encryption = FfiEventEncryption(encrypted = true, senderDeviceId = PEER_DEVICE, senderConfirmed = true),
    )

    private fun talk(request: String, event: JsonObject, room: String = ROOM) = FfiToDeviceMessageIn(
        sender = PEER,
        eventType = "$NAMESPACE.talk",
        contentJson = """{"version":1,"room_id":"$room","request_id":"$request","event":$event}""",
        encryption = FfiEventEncryption(encrypted = true, senderDeviceId = PEER_DEVICE, senderConfirmed = true),
    )

    private fun audioApplied(request: JsonObject) = FfiToDeviceMessageIn(
        sender = PEER,
        eventType = ASSISTANT_MEDIA_EVENT_TYPE,
        contentJson = JsonObject(request + ("type" to JsonPrimitive("applied"))).toString(),
        encryption = FfiEventEncryption(encrypted = true, senderDeviceId = PEER_DEVICE, senderConfirmed = true),
    )

    private fun captionProgress(request: String, sequence: Long, session: String = "caption-session") = FfiToDeviceMessageIn(
        sender = PEER,
        eventType = ASSISTANT_MEDIA_EVENT_TYPE,
        contentJson = buildJsonObject {
            put("version", 1)
            put("room_id", ROOM)
            put("request_id", request)
            put("talk_session_id", session)
            put("type", "caption_progress")
            put("direction", "output")
            put("medium", "audio")
            put("caption_seq", sequence)
        }.toString(),
        encryption = FfiEventEncryption(encrypted = true, senderDeviceId = PEER_DEVICE, senderConfirmed = true),
    )

    private fun reply(
        request: String,
        state: String = "ready",
        sender: String = PEER,
        callerDevice: String = CALLER_DEVICE,
        callerMember: String = "$CALLER:$CALLER_DEVICE",
        callId: String = "",
        origin: ULong = NOW,
        offersCaptions: Boolean? = null,
        offersTalk: String? = null,
        offersAudioOutput: Boolean = false,
        offersOpeningAudio: Boolean = false,
        preview: Boolean = false,
    ) = FfiEventIn(
        eventId = "\$ready",
        sender = sender,
        eventType = MEMBER_TYPE,
        stateKey = "_${sender}_${PEER_DEVICE}_m.call",
        originServerTs = origin,
        contentJson = """
            {"application":"m.call","scope":"m.room","call_id":"$callId","device_id":"$PEER_DEVICE","expires":60000,
             "$NAMESPACE":{"version":1,"purpose":"assistant-voice","request_id":"$request","state":"$state",
             ${offersCaptions?.let { """"captions":$it,""" }.orEmpty()}
             ${offersTalk?.let { """"talk_events":true,"talk_session_id":"$it",""" }.orEmpty()}
             "input_preview":$preview,"audio_output_control":$offersAudioOutput,
             "opening_audio":$offersOpeningAudio,
             "caller":{"user_id":"$CALLER","device_id":"$callerDevice","member_id":"$callerMember"}}}
        """.trimIndent(),
        encryption = FfiEventEncryption(encrypted = false, senderDeviceId = null, senderConfirmed = null),
    )

    private fun openingReply(
        request: String,
        type: String,
        session: String = "session",
        sampleKey: String = "end_sample",
        sample: Long? = null,
    ) = FfiToDeviceMessageIn(
        sender = PEER,
        eventType = ASSISTANT_MEDIA_EVENT_TYPE,
        contentJson = buildJsonObject {
            put("version", 1)
            put("room_id", ROOM)
            put("request_id", request)
            put("talk_session_id", session)
            put("type", type)
            put("direction", "input")
            put("medium", "audio")
            if (sample != null) put(sampleKey, sample)
        }.toString(),
        encryption = FfiEventEncryption(encrypted = true, senderDeviceId = PEER_DEVICE, senderConfirmed = true),
    )
}

private const val NAMESPACE = "io.openclaw.conversation"
private const val MEMBER_TYPE = "org.matrix.msc3401.call.member"
private const val ROOM = "!assistant:example.org"
private const val OTHER_ROOM = "!other:example.org"
private const val CALLER = "@caller:example.org"
private const val CALLER_DEVICE = "CALLERDEVICE"
private const val PEER = "@assistant:example.org"
private const val PEER_DEVICE = "PEERDEVICE"
private const val NOW = 100_000uL
private const val JOIN =
    """{"application":"m.call","scope":"m.room","call_id":"","device_id":"CALLERDEVICE","io.openclaw.conversation":{"existing":"preserved"}}"""

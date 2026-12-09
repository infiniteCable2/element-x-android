/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.ElementCallConnection
import io.element.android.call.api.ElementCallData
import io.element.android.call.api.ElementCallSnapshot
import io.element.android.call.api.rtc.MatrixRtcAudioLevel
import io.element.android.call.api.rtc.MatrixRtcConnectionState
import io.element.android.call.api.rtc.MatrixRtcFrameEncryptionState
import io.element.android.call.api.rtc.MatrixRtcTile
import io.element.android.call.api.rtc.MatrixRtcTileId
import io.element.android.call.api.rtc.MatrixRtcTileKind
import io.element.android.call.api.rtc.MatrixRtcTileRef
import io.element.android.call.api.rtc.MatrixRtcTileRoster
import io.element.android.call.api.rtc.MatrixRtcUnableToDecrypt
import io.element.android.call.api.rtc.id.RoomId
import io.element.android.call.api.rtc.id.UserId
import io.element.android.features.callnative.impl.AssistantVoicePeer
import io.element.android.features.callnative.impl.AssistantVoicePresentation
import io.element.android.features.callnative.impl.TalkActivity
import io.element.android.features.callnative.impl.TalkSessionState
import io.element.android.features.home.api.RoomConnectionStatus.Connection
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.RoomId as ChatRoomId
import io.element.android.libraries.preferences.api.store.AssistantChat
import kotlinx.collections.immutable.persistentMapOf
import org.junit.Test

class AssistantVoiceStateTest {
    private val own = tile("own", "@caller:example.org", "LOCAL")
    private val peer = tile("peer", "@assistant:example.org", "REMOTE")
    private val ready = setOf(AssistantVoicePeer(peer.userId.value, "REMOTE", peer.id.memberId))
    private val snapshot = ElementCallSnapshot(
        callData = ElementCallData(RoomId("!assistant:example.org"), isAudioCall = true, isStartingCall = true),
        connection = ElementCallConnection.Connected,
        ownTile = own,
        roster = roster(peer),
        audioLevels = persistentMapOf("own" to MatrixRtcAudioLevel(1f, 500), "peer" to MatrixRtcAudioLevel(1f, 500)),
    )
    private val activity = TalkActivity(
        TalkActivity.Connection.READY,
        TalkActivity.Input(TalkActivity.InputPhase.TRANSCRIBING, true, 1, "capture", null),
        TalkActivity.Work(2, 1, 1),
        TalkActivity.Output(1, TalkActivity.OutputState.SUBMITTED, TalkActivity.OutputPurpose.SPEECH),
    )

    @Test
    fun `only an authenticated ready camera tile supplies dot frames`() {
        val video = snapshot.copy(roster = roster(peer.copy(hasVideo = true)))
        assertThat(video.toVoiceState(ready).videoMemberId).isEqualTo(peer.id.memberId)
        assertThat(video.toVoiceState(emptySet()).videoMemberId).isNull()
        assertThat(video.copy(roster = roster(peer.copy(hasVideo = false))).toVoiceState(ready).videoMemberId).isNull()
        assertThat(video.copy(frameEncryption = persistentMapOf(peer.id.memberId to MatrixRtcFrameEncryptionState.MISSING_KEY))
            .toVoiceState(ready).videoMemberId).isNull()
    }

    @Test
    fun `room indicator follows only the active session in the confirmed chat`() {
        val account = SessionId("@caller:example.org")
        val room = ChatRoomId("!assistant:example.org")
        val chat = AssistantChat(account, room, confirmedAssistantUserId = "@assistant:example.org", confirmedAssistantDeviceId = "REMOTE")
        val connecting = AssistantVoiceOverlayState.Presentation(
            "attempt", sessionId = account, roomId = room,
            confirmedAssistantUserId = chat.confirmedAssistantUserId, confirmedAssistantDeviceId = chat.confirmedAssistantDeviceId,
        )
        val ready = connecting.copy(voice = AssistantVoiceState(AssistantVoicePhase.Muted, activity = activity))
        assertThat(assistantConnection(chat, "attempt", connecting)).isEqualTo(Connection.Connecting)
        assertThat(assistantConnection(chat, "attempt", ready.copy(voice = ready.voice.copy(openingAudioPending = true))))
            .isEqualTo(Connection.Connecting)
        assertThat(assistantConnection(chat, "attempt", ready)).isEqualTo(Connection.Connected)
        assertThat(assistantConnection(chat, null, ready)).isEqualTo(Connection.Confirmed)
        assertThat(assistantConnection(chat, "redial", ready)).isEqualTo(Connection.Confirmed)
        assertThat(assistantConnection(chat.copy(roomId = ChatRoomId("!other:example.org")), "attempt", ready)).isEqualTo(Connection.Confirmed)
        assertThat(assistantConnection(chat.copy(sessionId = SessionId("@other:example.org")), "attempt", ready)).isEqualTo(Connection.Confirmed)
        assertThat(assistantConnection(chat.copy(confirmedAssistantDeviceId = "REPLACEMENT"), "attempt", ready)).isEqualTo(Connection.Confirmed)
        assertThat(assistantConnection(chat.copy(confirmedAssistantDeviceId = null), "attempt", ready)).isEqualTo(Connection.Disconnected)
    }

    @Test
    fun `an ongoing call requires the same authorized assistant and respects revocation on the lockscreen`() {
        val target = AssistantChat(
            SessionId("@caller:example.org"), ChatRoomId("!assistant:example.org"), voiceEnabled = true,
            wakeWordWhileLocked = true, confirmedAssistantUserId = "@assistant:example.org", confirmedAssistantDeviceId = "REMOTE",
        )
        assertThat(target.allowsAssistantConversation(target, restricted = true)).isTrue()
        assertThat(target.allowsAssistantConversation(target.copy(toolboxEnabled = false), restricted = false)).isTrue()
        assertThat(target.allowsAssistantConversation(target.copy(voiceEnabled = false), restricted = false)).isFalse()
        assertThat(target.allowsAssistantConversation(target.copy(confirmedAssistantDeviceId = "REPLACEMENT"), restricted = false)).isFalse()
        assertThat(target.allowsAssistantConversation(target.copy(confirmedAssistantUserId = "@other:example.org"), restricted = false)).isFalse()
        assertThat(target.allowsAssistantConversation(target.copy(wakeWordWhileLocked = false), restricted = true)).isFalse()
        assertThat(target.allowsAssistantConversation(target.copy(wakeWordWhileLocked = false), restricted = false)).isTrue()
        assertThat(target.allowsAssistantConversation(null, restricted = false)).isFalse()
    }

    @Test
    fun `lock screen setup stays muted until the paired RTC peer is ready and ends if it is lost`() {
        val muted = snapshot.copy(isMicrophoneMuted = true)
        val absent = AssistantVoicePresentation()
        val confirmed = AssistantVoicePresentation(ready, talks(activity))
        assertThat(muted.toLockscreenVoiceState(absent, peer.userId.value, "REMOTE", microphoneReleased = false).phase)
            .isEqualTo(AssistantVoicePhase.Connecting)
        assertThat(muted.toLockscreenVoiceState(confirmed, peer.userId.value, "REMOTE", microphoneReleased = false).phase)
            .isEqualTo(AssistantVoicePhase.Muted)
        assertThat(snapshot.toLockscreenVoiceState(absent, peer.userId.value, "REMOTE", microphoneReleased = true).phase)
            .isEqualTo(AssistantVoicePhase.Ended)
        assertThat(snapshot.toLockscreenVoiceState(confirmed, peer.userId.value, "REMOTE", microphoneReleased = false).phase)
            .isEqualTo(AssistantVoicePhase.Ended)
        val unexpected = muted.copy(roster = roster(peer.copy(deviceId = "OTHER")))
        assertThat(unexpected.toLockscreenVoiceState(confirmed, peer.userId.value, "REMOTE", microphoneReleased = false).phase)
            .isEqualTo(AssistantVoicePhase.Ended)
    }

    @Test
    fun `native node lease requires the exact live ready RTC device and encryption`() {
        val presentation = AssistantVoicePresentation(ready, talks(activity))
        assertThat(snapshot.isReadyAssistantNodePeer(presentation, peer.userId.value, "REMOTE")).isTrue()
        assertThat(snapshot.isReadyAssistantNodePeer(presentation, peer.userId.value, "OTHER")).isFalse()
        assertThat(snapshot.isReadyAssistantNodePeer(presentation, "@other:example.org", "REMOTE")).isFalse()
        assertThat(snapshot.copy(isMicrophoneMuted = true).isReadyAssistantNodePeer(presentation, peer.userId.value, "REMOTE")).isTrue()
        assertThat(
            snapshot.copy(roster = roster(peer.copy(connection = MatrixRtcConnectionState.CONNECTING)))
            .isReadyAssistantNodePeer(presentation, peer.userId.value, "REMOTE")
        ).isFalse()
        assertThat(
            snapshot.copy(frameEncryption = persistentMapOf("peer" to MatrixRtcFrameEncryptionState.MISSING_KEY))
            .isReadyAssistantNodePeer(presentation, peer.userId.value, "REMOTE")
        ).isFalse()
    }

    @Test
    fun `loud audio without status capability is only connected`() {
        val activeAudio = snapshot.copy(ownTile = own.copy(isSpeaking = true), roster = roster(peer.copy(isSpeaking = true)))
        val state = activeAudio.toVoiceState(ready)
        assertThat(state.phase).isEqualTo(AssistantVoicePhase.Connected)
        assertThat(state.activity).isNull()
        assertThat(state.level).isEqualTo(1f)
        assertThat(state.talkStatus()).isNull()
    }

    @Test
    fun `readiness needs our media connection and the correlated decryptable peer`() {
        listOf(
            snapshot.copy(ownTile = null),
            snapshot.copy(ownTile = own.copy(connection = MatrixRtcConnectionState.CONNECTING)),
            snapshot.copy(roster = roster(peer.copy(unableToDecrypt = MatrixRtcUnableToDecrypt.BAD_KEY))),
            snapshot.copy(frameEncryption = persistentMapOf("own" to MatrixRtcFrameEncryptionState.ENCRYPTION_FAILED)),
            snapshot.copy(frameEncryption = persistentMapOf("peer" to MatrixRtcFrameEncryptionState.MISSING_KEY)),
        ).forEach { assertThat(it.toVoiceState(ready).phase).isEqualTo(AssistantVoicePhase.Connecting) }
        assertThat(snapshot.toVoiceState(emptySet()).phase).isEqualTo(AssistantVoicePhase.Connecting)
    }

    @Test
    fun `canonical dimensions are preserved despite loud local and remote audio`() {
        val state = snapshot.toVoiceState(ready, talks(activity))
        assertThat(state.phase).isEqualTo(AssistantVoicePhase.Connected)
        assertThat(state.activity).isEqualTo(activity)
        val muted = snapshot.copy(isMicrophoneMuted = true).toVoiceState(ready, talks(activity))
        assertThat(muted.phase).isEqualTo(AssistantVoicePhase.Muted)
        assertThat(muted.activity?.work?.running).isEqualTo(1)
        assertThat(muted.activity?.output?.state).isEqualTo(TalkActivity.OutputState.SUBMITTED)
    }

    @Test
    fun `preparing closed and missing activity retain their actual meaning without a timer`() {
        assertThat(snapshot.toVoiceState(ready, talks(activity.copy(connection = TalkActivity.Connection.PREPARING))).phase)
            .isEqualTo(AssistantVoicePhase.Connecting)
        assertThat(snapshot.toVoiceState(ready, talks(activity.copy(connection = TalkActivity.Connection.CLOSED))).phase)
            .isEqualTo(AssistantVoicePhase.Ended)
        val missing = snapshot.toVoiceState(ready, mapOf(ready.single() to TalkSessionState("session", -1)))
        assertThat(missing.phase).isEqualTo(AssistantVoicePhase.Connected)
        assertThat(missing.activity).isNull()
        assertThat(missing.isWaitingForSpeech).isFalse()
    }

    @Test
    fun `speech timeout only counts while talk is ready and idle`() {
        val waiting = activity.copy(
            input = activity.input.copy(phase = TalkActivity.InputPhase.LISTENING, pending = 0, captureId = null),
            work = TalkActivity.Work(0, 0, 0),
            output = activity.output.copy(state = TalkActivity.OutputState.IDLE),
        )
        val state = snapshot.toVoiceState(ready, talks(waiting))
        assertThat(state.isWaitingForSpeech).isTrue()
        assertThat(state.copy(phase = AssistantVoicePhase.Muted).isWaitingForSpeech).isFalse()
        val submitted = waiting.copy(output = activity.output)
        assertThat(state.copy(activity = submitted).isWaitingForSpeech).isTrue()
        listOf(TalkActivity.InputPhase.RECEIVING, TalkActivity.InputPhase.CANDIDATE).forEach { phase ->
            assertThat(state.copy(activity = submitted.copy(input = waiting.input.copy(phase = phase))).isWaitingForSpeech).isTrue()
        }
        listOf(
            waiting.copy(connection = TalkActivity.Connection.PREPARING),
            waiting.copy(input = waiting.input.copy(available = false)),
            waiting.copy(input = waiting.input.copy(pending = 1)),
            waiting.copy(input = waiting.input.copy(phase = TalkActivity.InputPhase.SPEECH)),
            waiting.copy(input = waiting.input.copy(phase = TalkActivity.InputPhase.TRANSCRIBING)),
            waiting.copy(work = waiting.work.copy(queued = 1)),
            waiting.copy(output = activity.output.copy(state = TalkActivity.OutputState.PREPARING)),
            waiting.copy(output = activity.output.copy(state = TalkActivity.OutputState.STREAMING)),
        ).forEach { assertThat(state.copy(activity = it).isWaitingForSpeech).isFalse() }
    }

    @Test
    fun `another device cannot supply our peers status`() {
        val other = AssistantVoicePeer(peer.userId.value, "OTHER", peer.id.memberId)
        assertThat(snapshot.toVoiceState(ready, mapOf(other to TalkSessionState("session", 1, activity))).activity).isNull()
    }

    private fun talks(value: TalkActivity) = mapOf(ready.single() to TalkSessionState("session", 1, value))

    private fun roster(value: MatrixRtcTile) = MatrixRtcTileRoster(
        listOf(MatrixRtcTileRef(value.id, value.userId, false)),
        mapOf(value.id to value),
    )

    private fun tile(member: String, user: String, device: String) = MatrixRtcTile(
        id = MatrixRtcTileId(member, MatrixRtcTileKind.PERSON),
        userId = UserId(user),
        deviceId = device,
        isHero = false,
        hasVideo = false,
        isMicrophoneMuted = false,
        isSpeaking = false,
        handRaisedAtMs = null,
        handRaisedPosition = null,
        connection = MatrixRtcConnectionState.CONNECTED,
        unableToDecrypt = null,
    )
}

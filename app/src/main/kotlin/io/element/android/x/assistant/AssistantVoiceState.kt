/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import io.element.android.call.api.ElementCallConnection
import io.element.android.call.api.ElementCallSnapshot
import io.element.android.call.api.rtc.MatrixRtcConnectionState
import io.element.android.call.api.rtc.MatrixRtcFrameEncryptionState
import io.element.android.call.api.rtc.MatrixRtcTileKind
import io.element.android.features.callnative.impl.AssistantOpeningAudioResult
import io.element.android.features.callnative.impl.AssistantVoiceAudioOutput
import io.element.android.features.callnative.impl.AssistantVoicePeer
import io.element.android.features.callnative.impl.AssistantVoicePresentation
import io.element.android.features.callnative.impl.TalkActivity
import io.element.android.features.callnative.impl.TalkInputOutcome
import io.element.android.features.callnative.impl.TalkSessionState

internal enum class AssistantVoicePhase {
    Connecting,
    Connected,
    Muted,
    Ended,
    NoSpeech,
    OpenChat,
    NotConfigured,
    Locked,
    Permission,
    DirectChatRequired,
    Busy,
    Failed,
}

internal val AssistantVoicePhase.isOngoing: Boolean
    get() = this == AssistantVoicePhase.Connecting || this == AssistantVoicePhase.Connected || this == AssistantVoicePhase.Muted

internal data class AssistantVoiceState(
    val phase: AssistantVoicePhase = AssistantVoicePhase.Connecting,
    val muted: Boolean = false,
    val level: Float = 0f,
    val activity: TalkActivity? = null,
    val inputOutcome: TalkInputOutcome? = null,
    val assistantName: String? = null,
    val audioOutput: AssistantVoiceAudioOutput? = null,
    val localOpeningMicrophoneReady: Boolean = false,
    val openingAudioPending: Boolean = false,
    val repeatOpeningSpeech: Boolean = false,
    val videoMemberId: String? = null,
    val waitingForTalk: Boolean = false,
    val talkDelayed: Boolean = false,
) {
    val isReadyForSpeech: Boolean
        get() = !openingAudioPending && phase == AssistantVoicePhase.Connected &&
            activity?.connection == TalkActivity.Connection.READY && activity.input.available

    val showActivity: Boolean
        get() = phase.isOngoing && (isProcessingSpeech || activity?.output?.state == TalkActivity.OutputState.STREAMING)

    val isProcessingSpeech: Boolean
        get() {
            val talk = activity?.takeIf { it.connection == TalkActivity.Connection.READY } ?: return false
            return talk.input.phase == TalkActivity.InputPhase.TRANSCRIBING || talk.input.pending > 0L ||
                talk.work.pending > 0L || talk.work.queued > 0L || talk.work.running > 0L ||
                talk.output.state == TalkActivity.OutputState.PREPARING
        }

    val isWaitingForSpeech: Boolean
        get() {
            val talk = activity ?: return false
            return isReadyForSpeech && talk.input.phase in waitingInputPhases && !isProcessingSpeech &&
                talk.output.state in inactiveOutputStates
        }
}

internal enum class AssistantSpeechPrompt {
    None,
    Opening,
    Repeat,
    Live;

    fun next(voice: AssistantVoiceState, openingResult: AssistantOpeningAudioResult?): AssistantSpeechPrompt = when (this) {
        None -> when {
            voice.localOpeningMicrophoneReady -> Opening
            voice.talkStatus() == AssistantTalkStatus.Ready && voice.isWaitingForSpeech -> Live
            else -> None
        }
        Opening -> when {
            !voice.isReadyForSpeech -> Opening
            openingResult == AssistantOpeningAudioResult.LiveOnly && voice.isWaitingForSpeech -> Repeat
            else -> Live
        }
        Repeat -> if (voice.activity?.input?.phase == TalkActivity.InputPhase.SPEECH || voice.isProcessingSpeech) Live else Repeat
        Live -> Live
    }
}

private val waitingInputPhases = setOf(TalkActivity.InputPhase.LISTENING, TalkActivity.InputPhase.RECEIVING, TalkActivity.InputPhase.CANDIDATE)
private val inactiveOutputStates = setOf(TalkActivity.OutputState.IDLE, TalkActivity.OutputState.SUBMITTED)

/** Native app control must belong to the same currently ready, decryptable RTC device as the pinned node link. */
internal fun ElementCallSnapshot.isReadyAssistantNodePeer(presentation: AssistantVoicePresentation, userId: String, deviceId: String): Boolean {
    val exactPeers = presentation.readyPeers.filter { it.userId == userId && it.deviceId == deviceId }.toSet()
    return toVoiceState(exactPeers, presentation.talkStates).phase.let { it == AssistantVoicePhase.Connected || it == AssistantVoicePhase.Muted }
}

/** Until the paired RTC peer is ready, a lock-screen call may only remain in muted setup. */
internal fun ElementCallSnapshot.toLockscreenVoiceState(
    presentation: AssistantVoicePresentation,
    userId: String,
    deviceId: String,
    microphoneReleased: Boolean,
): AssistantVoiceState {
    val local = ownTile
    val unexpectedParticipant = local != null && roster.ranked.any { tile ->
        tile.id.kind == MatrixRtcTileKind.PERSON && tile.connection == MatrixRtcConnectionState.CONNECTED &&
            tile.id != local.id && (tile.userId.value != userId || tile.deviceId != deviceId)
    }
    if (unexpectedParticipant || !microphoneReleased && !isMicrophoneMuted) return AssistantVoiceState(AssistantVoicePhase.Ended)
    val exact = presentation.readyPeers.filter { it.userId == userId && it.deviceId == deviceId }.toSet()
    val state = toVoiceState(exact, presentation.talkStates, presentation.audioOutputs)
    return if (microphoneReleased && state.phase == AssistantVoicePhase.Connecting) {
        AssistantVoiceState(AssistantVoicePhase.Ended)
    } else {
        state
    }
}

internal fun ElementCallSnapshot.toVoiceState(
    readyPeers: Set<AssistantVoicePeer>,
    talkStates: Map<AssistantVoicePeer, TalkSessionState> = emptyMap(),
    audioOutputs: Map<AssistantVoicePeer, AssistantVoiceAudioOutput> = emptyMap(),
): AssistantVoiceState {
    val peer = roster.ranked.firstOrNull {
        val deviceId = it.deviceId
        it.id.kind == MatrixRtcTileKind.PERSON && it.connection == MatrixRtcConnectionState.CONNECTED &&
            it.unableToDecrypt == null && deviceId != null &&
            AssistantVoicePeer(it.userId.value, deviceId, it.id.memberId) in readyPeers
    }
    val own = ownTile
    if (connection !is ElementCallConnection.Connected || own?.connection != MatrixRtcConnectionState.CONNECTED || peer == null ||
        listOfNotNull(frameEncryption[own.id.memberId], frameEncryption[peer.id.memberId]).any { it != MatrixRtcFrameEncryptionState.OK }
    ) {
        return AssistantVoiceState(AssistantVoicePhase.Connecting, isMicrophoneMuted)
    }

    val readyPeer = AssistantVoicePeer(peer.userId.value, checkNotNull(peer.deviceId), peer.id.memberId)
    val talk = talkStates[readyPeer]
    val activity = talk?.activity
    val phase = when {
        activity?.connection == TalkActivity.Connection.CLOSED -> AssistantVoicePhase.Ended
        activity?.connection == TalkActivity.Connection.PREPARING -> AssistantVoicePhase.Connecting
        isMicrophoneMuted -> AssistantVoicePhase.Muted
        else -> AssistantVoicePhase.Connected
    }
    val local = if (isMicrophoneMuted) 0f else audioLevels[own.id.memberId]?.level ?: 0f
    val remote = audioLevels[peer.id.memberId]?.level ?: 0f
    return AssistantVoiceState(
        phase = phase,
        muted = isMicrophoneMuted,
        level = maxOf(local, remote).coerceIn(0f, 1f),
        videoMemberId = peer.id.memberId.takeIf { peer.hasVideo },
        activity = activity,
        waitingForTalk = talk != null && activity == null,
        inputOutcome = talk?.inputOutcome,
        audioOutput = audioOutputs[readyPeer]?.takeIf { phase == AssistantVoicePhase.Connected || phase == AssistantVoicePhase.Muted },
    )
}

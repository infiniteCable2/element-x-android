/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import androidx.annotation.StringRes
import io.element.android.features.callnative.impl.TalkActivity
import io.element.android.x.R

internal enum class AssistantVoiceSignal {
    Connecting,
    Ready,
    Input,
    Work,
    Output,
    Ended,
    Neutral,
}

// Preserve the detailed signal for audio and animation, but keep the visible wording short.
internal enum class AssistantTalkStatus(
    @StringRes val label: Int,
    val signal: AssistantVoiceSignal,
) {
    PreparingInput(R.string.screen_assistant_voice_connecting, AssistantVoiceSignal.Connecting),
    Ready(R.string.screen_assistant_voice_ready, AssistantVoiceSignal.Ready),
    RepeatSpeech(R.string.screen_assistant_repeat_speech_compact, AssistantVoiceSignal.Ready),
    Receiving(R.string.screen_assistant_voice_ready, AssistantVoiceSignal.Input),
    CheckingSpeech(R.string.screen_assistant_voice_ready, AssistantVoiceSignal.Input),
    UserSpeaking(R.string.screen_assistant_voice_ready, AssistantVoiceSignal.Input),
    Transcribing(R.string.screen_assistant_compact_working, AssistantVoiceSignal.Work),
    Working(R.string.screen_assistant_compact_working, AssistantVoiceSignal.Work),
    Queued(R.string.screen_assistant_compact_working, AssistantVoiceSignal.Work),
    Pending(R.string.screen_assistant_compact_working, AssistantVoiceSignal.Work),
    PreparingAudio(R.string.screen_assistant_compact_working, AssistantVoiceSignal.Work),
    Speaking(R.string.screen_assistant_compact_replying, AssistantVoiceSignal.Output),
    Greeting(R.string.screen_assistant_compact_replying, AssistantVoiceSignal.Output),
    WaitPrompt(R.string.screen_assistant_compact_replying, AssistantVoiceSignal.Output),
    SendingAudio(R.string.screen_assistant_compact_replying, AssistantVoiceSignal.Output),
    AudioSubmitted(R.string.screen_assistant_voice_connected, AssistantVoiceSignal.Neutral),
    InputUnavailable(R.string.screen_assistant_compact_unavailable, AssistantVoiceSignal.Neutral),
    InputUnknown(R.string.screen_assistant_voice_connected, AssistantVoiceSignal.Neutral),
}

internal fun AssistantVoiceState.talkStatus(): AssistantTalkStatus? {
    if (openingAudioPending && phase.isOngoing && !muted && phase != AssistantVoicePhase.Muted) {
        return if (localOpeningMicrophoneReady) AssistantTalkStatus.Ready else AssistantTalkStatus.PreparingInput
    }
    if (phase != AssistantVoicePhase.Connected && phase != AssistantVoicePhase.Muted) return null
    val talk = activity?.takeIf { it.connection == TalkActivity.Connection.READY } ?: return null
    val micMuted = muted || phase == AssistantVoicePhase.Muted

    val streaming = talk.output.state == TalkActivity.OutputState.STREAMING
    return when {
        streaming && talk.output.purpose == TalkActivity.OutputPurpose.SPEECH -> AssistantTalkStatus.Speaking
        talk.work.running > 0 -> AssistantTalkStatus.Working
        talk.work.queued > 0 -> AssistantTalkStatus.Queued
        talk.work.pending > 0 -> AssistantTalkStatus.Pending
        talk.input.phase == TalkActivity.InputPhase.TRANSCRIBING -> AssistantTalkStatus.Transcribing
        !micMuted && talk.input.available && talk.input.phase == TalkActivity.InputPhase.SPEECH -> AssistantTalkStatus.UserSpeaking
        !micMuted && talk.input.available && talk.input.phase == TalkActivity.InputPhase.CANDIDATE -> AssistantTalkStatus.CheckingSpeech
        talk.input.pending > 0 -> AssistantTalkStatus.Pending
        streaming -> when (talk.output.purpose) {
            TalkActivity.OutputPurpose.GREETING -> AssistantTalkStatus.Greeting
            TalkActivity.OutputPurpose.WAITING -> AssistantTalkStatus.WaitPrompt
            else -> AssistantTalkStatus.SendingAudio
        }
        talk.output.state == TalkActivity.OutputState.PREPARING -> AssistantTalkStatus.PreparingAudio
        micMuted -> null
        repeatOpeningSpeech && isWaitingForSpeech -> AssistantTalkStatus.RepeatSpeech
        talk.input.phase == TalkActivity.InputPhase.RECEIVING && talk.input.available -> AssistantTalkStatus.Receiving
        talk.input.phase == TalkActivity.InputPhase.LISTENING && talk.input.available -> AssistantTalkStatus.Ready
        // Submitted is a transport milestone. A new listening state can supersede it.
        talk.output.state == TalkActivity.OutputState.SUBMITTED -> AssistantTalkStatus.AudioSubmitted
        !talk.input.available -> AssistantTalkStatus.InputUnavailable
        else -> AssistantTalkStatus.InputUnknown
    }
}

internal fun AssistantVoicePhase.signal(): AssistantVoiceSignal = when (this) {
    AssistantVoicePhase.Connecting -> AssistantVoiceSignal.Connecting
    AssistantVoicePhase.Ended, AssistantVoicePhase.NoSpeech, AssistantVoicePhase.Failed -> AssistantVoiceSignal.Ended
    else -> AssistantVoiceSignal.Neutral
}

@StringRes
internal fun AssistantVoiceState.displayLabel(status: AssistantTalkStatus?): Int = when {
    phase == AssistantVoicePhase.Muted || muted && phase.isOngoing -> R.string.screen_assistant_voice_muted
    status == AssistantTalkStatus.Ready && openingAudioPending -> phase.label()
    else -> status?.label ?: phase.label()
}

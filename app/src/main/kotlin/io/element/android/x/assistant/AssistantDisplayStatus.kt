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

internal enum class AssistantTalkStatus(
    @StringRes val label: Int,
    val signal: AssistantVoiceSignal,
    @StringRes val compactLabel: Int = label,
) {
    StartingSpeech(R.string.screen_assistant_speech_starting, AssistantVoiceSignal.Connecting),
    StatusDelayed(R.string.screen_assistant_status_delayed, AssistantVoiceSignal.Neutral),
    PreparingInput(R.string.screen_assistant_voice_connecting, AssistantVoiceSignal.Connecting),
    Ready(R.string.screen_assistant_voice_ready, AssistantVoiceSignal.Ready),
    RepeatSpeech(R.string.screen_assistant_repeat_speech, AssistantVoiceSignal.Ready, R.string.screen_assistant_repeat_speech_compact),
    Receiving(R.string.screen_assistant_input_receiving, AssistantVoiceSignal.Input, R.string.screen_assistant_compact_receiving),
    CheckingSpeech(R.string.screen_assistant_input_candidate, AssistantVoiceSignal.Input, R.string.screen_assistant_compact_candidate),
    UserSpeaking(R.string.screen_assistant_voice_speaking, AssistantVoiceSignal.Input),
    Transcribing(R.string.screen_assistant_input_transcribing, AssistantVoiceSignal.Work, R.string.screen_assistant_compact_transcribing),
    Working(R.string.screen_assistant_work_running, AssistantVoiceSignal.Work, R.string.screen_assistant_compact_working),
    Queued(R.string.screen_assistant_work_queued, AssistantVoiceSignal.Work),
    Pending(R.string.screen_assistant_work_pending, AssistantVoiceSignal.Work),
    PreparingAudio(R.string.screen_assistant_output_preparing, AssistantVoiceSignal.Work, R.string.screen_assistant_compact_preparing),
    Speaking(R.string.screen_assistant_voice_replying, AssistantVoiceSignal.Output, R.string.screen_assistant_compact_replying),
    Greeting(R.string.screen_assistant_output_greeting, AssistantVoiceSignal.Output),
    WaitPrompt(R.string.screen_assistant_output_wait_prompt, AssistantVoiceSignal.Output),
    SendingAudio(R.string.screen_assistant_output_streaming, AssistantVoiceSignal.Output, R.string.screen_assistant_compact_streaming),
    AudioSubmitted(R.string.screen_assistant_output_submitted, AssistantVoiceSignal.Neutral, R.string.screen_assistant_compact_submitted),
    InputUnavailable(R.string.screen_assistant_input_unavailable, AssistantVoiceSignal.Neutral, R.string.screen_assistant_compact_unavailable),
    InputUnknown(R.string.screen_assistant_input_unknown, AssistantVoiceSignal.Neutral, R.string.screen_assistant_compact_unknown),
}

internal fun AssistantVoiceState.talkStatus(): AssistantTalkStatus? {
    if (openingAudioPending && phase.isOngoing && !muted && phase != AssistantVoicePhase.Muted) {
        return if (localOpeningMicrophoneReady) AssistantTalkStatus.Ready else AssistantTalkStatus.PreparingInput
    }
    if (phase != AssistantVoicePhase.Connected && phase != AssistantVoicePhase.Muted) return null
    if (waitingForTalk && !muted && phase == AssistantVoicePhase.Connected) {
        return if (talkDelayed) AssistantTalkStatus.StatusDelayed else AssistantTalkStatus.StartingSpeech
    }
    val talk = activity?.takeIf { it.connection == TalkActivity.Connection.READY } ?: return null
    val micMuted = muted || phase == AssistantVoicePhase.Muted

    val streaming = talk.output.state == TalkActivity.OutputState.STREAMING
    return when {
        streaming && talk.output.purpose == TalkActivity.OutputPurpose.SPEECH -> AssistantTalkStatus.Speaking
        talk.work.running > 0 -> AssistantTalkStatus.Working
        talk.work.queued > 0 -> AssistantTalkStatus.Queued
        talk.work.pending > 0 -> AssistantTalkStatus.Pending
        talk.input.phase == TalkActivity.InputPhase.TRANSCRIBING -> AssistantTalkStatus.Transcribing
        !micMuted && talk.input.phase == TalkActivity.InputPhase.SPEECH -> AssistantTalkStatus.UserSpeaking
        !micMuted && talk.input.phase == TalkActivity.InputPhase.CANDIDATE -> AssistantTalkStatus.CheckingSpeech
        talk.input.pending > 0 -> AssistantTalkStatus.Pending
        streaming -> when (talk.output.purpose) {
            TalkActivity.OutputPurpose.GREETING -> AssistantTalkStatus.Greeting
            TalkActivity.OutputPurpose.WAITING -> AssistantTalkStatus.WaitPrompt
            else -> AssistantTalkStatus.SendingAudio
        }
        talk.output.state == TalkActivity.OutputState.PREPARING -> AssistantTalkStatus.PreparingAudio
        micMuted -> null
        repeatOpeningSpeech && isWaitingForSpeech -> AssistantTalkStatus.RepeatSpeech
        talk.input.phase == TalkActivity.InputPhase.RECEIVING -> AssistantTalkStatus.Receiving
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


// Keep the primary Talk state for turn handling while showing simultaneous input and work.
internal fun AssistantVoiceState.displayLabel(status: AssistantTalkStatus?): Int = when {
    status?.signal == AssistantVoiceSignal.Work && !muted && phase == AssistantVoicePhase.Connected &&
        activity?.input?.phase == TalkActivity.InputPhase.SPEECH -> R.string.screen_assistant_parallel_speech
    else -> status?.compactLabel ?: phase.label()
}

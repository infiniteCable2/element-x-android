/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.callnative.impl.TalkActivity
import org.junit.Test

class AssistantDisplayStatusTest {
    private val ready = TalkActivity(
        connection = TalkActivity.Connection.READY,
        input = TalkActivity.Input(TalkActivity.InputPhase.LISTENING, true, 0, null, null),
        work = TalkActivity.Work(0, 0, 0),
        output = TalkActivity.Output(0, TalkActivity.OutputState.IDLE, null),
    )
    private val connected = AssistantVoiceState(AssistantVoicePhase.Connected)

    @Test
    fun `transport alone does not announce speech readiness`() {
        assertThat(connected.isReadyForSpeech).isFalse()
        assertThat(connected.talkStatus()).isNull()
        assertThat(connected.copy(activity = ready.copy(input = ready.input.copy(available = false))).isReadyForSpeech).isFalse()
        assertThat(connected.copy(activity = ready).isReadyForSpeech).isTrue()
    }

    @Test
    fun `status follows processing then answer then listening`() {
        val processing = ready.copy(work = TalkActivity.Work(0, 0, 1))
        val replying = processing.copy(output = TalkActivity.Output(1, TalkActivity.OutputState.STREAMING, TalkActivity.OutputPurpose.SPEECH))
        assertThat(connected.copy(activity = processing).talkStatus()).isEqualTo(AssistantTalkStatus.Working)
        assertThat(connected.copy(activity = replying).talkStatus()).isEqualTo(AssistantTalkStatus.Speaking)
        assertThat(connected.copy(activity = ready).talkStatus()).isEqualTo(AssistantTalkStatus.Ready)
    }

    @Test
    fun `confirmed Talk input supplies the speaking status even during silent RTC frames`() {
        val confirmedSpeech = ready.copy(input = ready.input.copy(phase = TalkActivity.InputPhase.SPEECH))
        assertThat(connected.copy(activity = confirmedSpeech).talkStatus()).isEqualTo(AssistantTalkStatus.UserSpeaking)
        assertThat(connected.copy(phase = AssistantVoicePhase.Muted, activity = confirmedSpeech).talkStatus()).isNull()
    }

    @Test
    fun `ongoing playback and actual work outrank an older input phase`() {
        val working = ready.copy(
            input = ready.input.copy(phase = TalkActivity.InputPhase.SPEECH, pending = 1),
            work = TalkActivity.Work(0, 0, 1),
            output = TalkActivity.Output(1, TalkActivity.OutputState.SUBMITTED, TalkActivity.OutputPurpose.SPEECH),
        )
        assertThat(connected.copy(activity = working).talkStatus()).isEqualTo(AssistantTalkStatus.Working)
        val streaming = working.copy(output = working.output.copy(state = TalkActivity.OutputState.STREAMING))
        assertThat(connected.copy(activity = streaming, level = 0f).talkStatus()).isEqualTo(AssistantTalkStatus.Speaking)
    }

    @Test
    fun `transcription is visible even while further input is unavailable`() {
        val transcribing = ready.copy(input = ready.input.copy(phase = TalkActivity.InputPhase.TRANSCRIBING, available = false))
        assertThat(connected.copy(activity = transcribing).talkStatus()).isEqualTo(AssistantTalkStatus.Transcribing)
    }

    @Test
    fun `muting the microphone leaves remote work and audio visible`() {
        val muted = connected.copy(phase = AssistantVoicePhase.Muted, muted = true)
        val queued = ready.copy(work = TalkActivity.Work(2, 1, 0))
        val waiting = queued.copy(output = TalkActivity.Output(1, TalkActivity.OutputState.STREAMING, TalkActivity.OutputPurpose.WAITING))
        assertThat(muted.copy(activity = queued).talkStatus()).isEqualTo(AssistantTalkStatus.Queued)
        assertThat(muted.copy(activity = waiting).talkStatus()).isEqualTo(AssistantTalkStatus.Queued)
        assertThat(muted.copy(activity = waiting.copy(work = ready.work)).talkStatus()).isEqualTo(AssistantTalkStatus.WaitPrompt)
        assertThat(muted.copy(activity = ready).talkStatus()).isNull()
    }

    @Test
    fun `completed submission and restored input are different signals`() {
        val submitted = ready.copy(
            input = ready.input.copy(available = false),
            output = TalkActivity.Output(1, TalkActivity.OutputState.SUBMITTED, TalkActivity.OutputPurpose.SPEECH),
        )
        assertThat(connected.copy(activity = submitted).talkStatus()).isEqualTo(AssistantTalkStatus.AudioSubmitted)
        assertThat(connected.copy(activity = submitted.copy(input = ready.input)).talkStatus()).isEqualTo(AssistantTalkStatus.Ready)
    }

    @Test
    fun `the band distinguishes readiness from captured speech and completion`() {
        val receiving = ready.copy(input = ready.input.copy(phase = TalkActivity.InputPhase.RECEIVING))
        assertThat(connected.copy(activity = ready).talkStatus()?.signal).isEqualTo(AssistantVoiceSignal.Ready)
        assertThat(connected.copy(activity = receiving).talkStatus()?.signal).isEqualTo(AssistantVoiceSignal.Input)
        assertThat(AssistantVoicePhase.Connecting.signal()).isEqualTo(AssistantVoiceSignal.Connecting)
        assertThat(AssistantVoicePhase.Ended.signal()).isEqualTo(AssistantVoiceSignal.Ended)
    }
}

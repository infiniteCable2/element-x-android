/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.callnative.impl.AssistantOpeningAudioResult
import io.element.android.features.callnative.impl.AssistantVoicePeer
import io.element.android.features.callnative.impl.AssistantVoicePresentation
import io.element.android.features.callnative.impl.TalkActivity
import io.element.android.features.callnative.impl.TalkSessionState
import io.element.android.x.R
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
    fun shortLabelsRequireCurrentTalkAndPreserveMuteAndErrors() {
        fun label(state: AssistantVoiceState) = state.displayLabel(state.talkStatus())
        assertThat(label(connected)).isEqualTo(R.string.screen_assistant_voice_connected)
        assertThat(label(connected.copy(phase = AssistantVoicePhase.Connecting))).isEqualTo(R.string.screen_assistant_voice_connecting)
        assertThat(label(connected.copy(openingAudioPending = true, localOpeningMicrophoneReady = true)))
            .isEqualTo(R.string.screen_assistant_voice_connected)
        for (phase in TalkActivity.InputPhase.entries) {
            val state = connected.copy(activity = ready.copy(input = ready.input.copy(phase = phase)))
            val expected = when (phase) {
                TalkActivity.InputPhase.TRANSCRIBING -> R.string.screen_assistant_compact_working
                TalkActivity.InputPhase.UNKNOWN -> R.string.screen_assistant_voice_connected
                else -> R.string.screen_assistant_voice_ready
            }
            assertThat(label(state)).isEqualTo(expected)
            val unavailable = connected.copy(activity = ready.copy(input = ready.input.copy(phase = phase, available = false)))
            assertThat(label(unavailable)).isNotEqualTo(R.string.screen_assistant_voice_ready)
        }
        val working = connected.copy(activity = ready.copy(work = TalkActivity.Work(0, 1, 0)))
        assertThat(label(working)).isEqualTo(R.string.screen_assistant_compact_working)
        assertThat(label(working.copy(muted = true))).isEqualTo(R.string.screen_assistant_voice_muted)
        for (purpose in TalkActivity.OutputPurpose.entries) {
            val speaking = connected.copy(activity = ready.copy(output = TalkActivity.Output(1, TalkActivity.OutputState.STREAMING, purpose)))
            assertThat(label(speaking)).isEqualTo(R.string.screen_assistant_compact_replying)
            assertThat(speaking.showActivity).isTrue()
        }
        assertThat(label(connected.copy(phase = AssistantVoicePhase.Ended, muted = true))).isEqualTo(R.string.screen_assistant_voice_ended)
        assertThat(label(connected.copy(phase = AssistantVoicePhase.Failed, muted = true))).isEqualTo(R.string.screen_assistant_voice_failed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun delayedStatusNeverTriggersReadyToneAndRecoversOnActualActivity() = runTest {
        val peer = AssistantVoicePeer("caller", "device", "member")
        fun offered(id: String, activity: TalkActivity? = null) =
            AssistantVoicePresentation(talkStates = mapOf(peer to TalkSessionState(id, 1, activity)))
        val flow = MutableStateFlow(offered("a"))
        val seen = mutableListOf<String?>()
        backgroundScope.launch { flow.delayedTalkSession().toList(seen) }
        advanceTimeBy(4_000)
        flow.value = offered("b")
        advanceTimeBy(4_999)
        assertThat(seen.filterNotNull()).isEmpty()
        advanceTimeBy(1)
        runCurrent()
        assertThat(seen.last()).isEqualTo("b")
        val missing = connected
        assertThat(missing.displayLabel(missing.talkStatus())).isEqualTo(R.string.screen_assistant_voice_connected)
        assertThat(AssistantSpeechPrompt.None.next(missing, null)).isEqualTo(AssistantSpeechPrompt.None)
        flow.value = offered("b", ready)
        runCurrent()
        assertThat(seen.last()).isNull()
        val live = connected.copy(activity = ready)
        assertThat(AssistantSpeechPrompt.None.next(live, null)).isEqualTo(AssistantSpeechPrompt.Live)
        assertThat(live.copy(activity = ready.copy(work = TalkActivity.Work(0, 0, 1))).showActivity).isTrue()
    }

    @Test
    fun `the tone waits for usable listening and the indicator follows processing and audio independently`() {
        val work = ready.copy(work = TalkActivity.Work(0, 0, 1))
        val answer = ready.copy(output = TalkActivity.Output(1, TalkActivity.OutputState.STREAMING, TalkActivity.OutputPurpose.SPEECH))
        val input = ready.copy(input = ready.input.copy(phase = TalkActivity.InputPhase.SPEECH))
        for (activity in listOf(work, answer, input)) {
            val state = connected.copy(activity = activity)
            assertThat(AssistantSpeechPrompt.None.next(state, null)).isEqualTo(AssistantSpeechPrompt.None)
            assertThat(state.showActivity).isEqualTo(activity != input)
        }
        assertThat(connected.copy(activity = ready).showActivity).isFalse()
        assertThat(AssistantSpeechPrompt.None.next(connected.copy(activity = ready), null)).isEqualTo(AssistantSpeechPrompt.Live)
    }

    @Test
    fun `transport alone does not announce speech readiness`() {
        assertThat(connected.isReadyForSpeech).isFalse()
        assertThat(connected.talkStatus()).isNull()
        assertThat(connected.copy(activity = ready.copy(input = ready.input.copy(available = false))).isReadyForSpeech).isFalse()
        assertThat(connected.copy(activity = ready).isReadyForSpeech).isTrue()
    }

    @Test
    fun `repeat prompt follows an earlier opening cue and clears on recognised speech`() {
        val live = connected.copy(activity = ready)
        val opening = live.copy(openingAudioPending = true, localOpeningMicrophoneReady = true)
        val stalled = opening.copy(localOpeningMicrophoneReady = false)
        assertThat(opening.talkStatus()).isEqualTo(AssistantTalkStatus.Ready)
        assertThat(stalled.talkStatus()).isEqualTo(AssistantTalkStatus.PreparingInput)
        assertThat(AssistantSpeechPrompt.None.next(opening, null)).isEqualTo(AssistantSpeechPrompt.Opening)
        assertThat(AssistantSpeechPrompt.Opening.next(stalled, null)).isEqualTo(AssistantSpeechPrompt.Opening)
        val repeat = AssistantSpeechPrompt.Opening.next(live, AssistantOpeningAudioResult.LiveOnly)
        assertThat(repeat).isEqualTo(AssistantSpeechPrompt.Repeat)
        assertThat(live.copy(repeatOpeningSpeech = true).talkStatus()).isEqualTo(AssistantTalkStatus.RepeatSpeech)
        val speaking = live.copy(activity = ready.copy(input = ready.input.copy(phase = TalkActivity.InputPhase.SPEECH)))
        assertThat(repeat.next(speaking, AssistantOpeningAudioResult.LiveOnly)).isEqualTo(AssistantSpeechPrompt.Live)
        assertThat(AssistantSpeechPrompt.Live.next(live, AssistantOpeningAudioResult.LiveOnly)).isEqualTo(AssistantSpeechPrompt.Live)
    }

    @Test
    fun `successful prefix or ordinary live input needs no repeat prompt`() {
        val live = connected.copy(activity = ready)
        val processing = live.copy(activity = ready.copy(work = TalkActivity.Work(0, 0, 1)))
        assertThat(AssistantSpeechPrompt.None.next(live, AssistantOpeningAudioResult.LiveOnly)).isEqualTo(AssistantSpeechPrompt.Live)
        assertThat(AssistantSpeechPrompt.Opening.next(live, AssistantOpeningAudioResult.Transferred)).isEqualTo(AssistantSpeechPrompt.Live)
        assertThat(AssistantSpeechPrompt.Opening.next(processing, AssistantOpeningAudioResult.LiveOnly)).isEqualTo(AssistantSpeechPrompt.Live)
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

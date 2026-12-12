/*
 * Copyright (c) 2026 Element Creations Ltd.
 * Copyright 2026 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

@file:OptIn(ExperimentalTestApi::class)

package io.element.android.libraries.textcomposer

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.AndroidComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.textcomposer.model.MessageComposerMode
import io.element.android.libraries.textcomposer.model.TextEditorState
import io.element.android.libraries.textcomposer.model.VoiceMessageRecorderEvent
import io.element.android.libraries.textcomposer.model.VoiceMessageState
import io.element.android.libraries.textcomposer.model.aTextEditorStateMarkdown
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.wysiwyg.display.TextDisplay
import org.junit.Test

class TextComposerEndButtonTest : RobolectricTest() {
    @Test
    fun `editing a message with text shows the send edited message button`() = runAndroidComposeUiTest {
        setTextComposer(text = "Some text", composerMode = aMessageComposerModeEdit())
        onNodeWithContentDescription(getString(CommonStrings.action_send_edited_message)).assertIsDisplayed()
    }

    @Test
    fun `emptying the composer while editing keeps the send edited message button`() = runAndroidComposeUiTest {
        setTextComposer(text = "", composerMode = aMessageComposerModeEdit())
        onNodeWithContentDescription(getString(CommonStrings.action_send_edited_message)).assertIsDisplayed()
        onNodeWithContentDescription(getString(CommonStrings.a11y_voice_message_record)).assertDoesNotExist()
    }

    @Test
    fun `emptying the composer while editing a caption keeps the send edited message button`() = runAndroidComposeUiTest {
        setTextComposer(text = "", composerMode = aMessageComposerModeEditCaption(content = "An existing caption"))
        onNodeWithContentDescription(getString(CommonStrings.action_send_edited_message)).assertIsDisplayed()
        onNodeWithContentDescription(getString(CommonStrings.a11y_voice_message_record)).assertDoesNotExist()
    }

    @Test
    fun `an empty composer outside of edition still offers to record a voice message`() = runAndroidComposeUiTest {
        setTextComposer(text = "", composerMode = MessageComposerMode.Normal)
        onNodeWithContentDescription(getString(CommonStrings.a11y_voice_message_record)).assertIsDisplayed()
    }

    @Test
    fun `tapping microphone keeps the existing record and preview flow`() = runAndroidComposeUiTest {
        val events = mutableListOf<VoiceMessageRecorderEvent>()
        setTextComposer(text = "", composerMode = MessageComposerMode.Normal, onVoiceRecorderEvent = { events.add(it) })

        onNodeWithContentDescription(getString(CommonStrings.a11y_voice_message_record)).performClick()

        assertThat(events).containsExactly(VoiceMessageRecorderEvent.Start)
    }

    @Test
    fun `holding microphone starts quick recording and releasing sends`() = runAndroidComposeUiTest {
        val events = mutableListOf<VoiceMessageRecorderEvent>()
        setTextComposer(text = "", composerMode = MessageComposerMode.Normal, onVoiceRecorderEvent = { events.add(it) })

        onNodeWithContentDescription(getString(CommonStrings.a11y_voice_message_record)).performTouchInput { longClick() }

        assertThat(events).containsExactly(VoiceMessageRecorderEvent.StartQuick, VoiceMessageRecorderEvent.StopAndSend).inOrder()
    }

    @Test
    fun `swiping left after holding microphone cancels quick recording`() = runAndroidComposeUiTest {
        val events = mutableListOf<VoiceMessageRecorderEvent>()
        setTextComposer(text = "", composerMode = MessageComposerMode.Normal, onVoiceRecorderEvent = { events.add(it) })

        onNodeWithContentDescription(getString(CommonStrings.a11y_voice_message_record)).performTouchInput {
            down(center)
            advanceEventTime(700)
            moveTo(center.copy(x = center.x - 120f))
            up()
        }

        assertThat(events).containsExactly(VoiceMessageRecorderEvent.StartQuick, VoiceMessageRecorderEvent.Cancel).inOrder()
    }

    @Test
    fun `room editor spans both toolbar actions and sits above them`() = runAndroidComposeUiTest {
        setTextComposer(text = "A longer draft", composerMode = MessageComposerMode.Normal, draftContent = {})
        val editor = onNodeWithTag("text_editor", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val plus = onNodeWithContentDescription(getString(R.string.rich_text_editor_a11y_add_attachment)).fetchSemanticsNode().boundsInRoot
        val send = onNodeWithContentDescription(getString(CommonStrings.action_send_message)).fetchSemanticsNode().boundsInRoot
        assertThat(editor.bottom).isAtMost(plus.top)
        assertThat(editor.left).isLessThan(plus.center.x)
        assertThat(editor.right).isGreaterThan(send.center.x)
    }

    private fun AndroidComposeUiTest<ComponentActivity>.getString(resId: Int): String {
        return activity!!.getString(resId)
    }

    @Test
    fun `the recording toolbar keeps an existing draft and offers cancel instead of adding a file`() = runAndroidComposeUiTest {
        var cancellations = 0
        setTextComposer("Existing draft", MessageComposerMode.Normal, draftContent = {}, onCancelToolbarRecording = { cancellations++ })
        onNodeWithTag("text_editor", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithContentDescription(getString(R.string.rich_text_editor_a11y_add_attachment)).assertDoesNotExist()
        onNodeWithContentDescription(getString(CommonStrings.a11y_delete)).performClick()
        assertThat(cancellations).isEqualTo(1)
    }

    @Test
    fun `recording without a draft leaves the space above the toolbar empty`() = runAndroidComposeUiTest {
        setTextComposer("", MessageComposerMode.Normal, draftContent = {}, onCancelToolbarRecording = {})
        onNodeWithTag("text_editor", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithContentDescription(getString(CommonStrings.a11y_delete)).assertIsDisplayed()
    }

    @Test
    fun `empty room editor shares the toolbar until focused and collapses again on blur`() = runAndroidComposeUiTest {
        val state = aTextEditorStateMarkdown() as TextEditorState.Markdown
        setTextComposer("", MessageComposerMode.Normal, draftContent = {}, state = state)
        val editor = onNodeWithTag("text_editor", useUnmergedTree = true)
        val plus = onNodeWithContentDescription(getString(R.string.rich_text_editor_a11y_add_attachment))
        fun assertInline() {
            val bounds = editor.fetchSemanticsNode().boundsInRoot
            val button = plus.fetchSemanticsNode().boundsInRoot
            assertThat(bounds.left).isAtLeast(button.right)
            assertThat(bounds.center.y).isAtLeast(button.top)
            assertThat(bounds.center.y).isAtMost(button.bottom)
        }
        assertInline()
        runOnIdle { state.state.hasFocus = true }
        assertThat(editor.fetchSemanticsNode().boundsInRoot.bottom).isAtMost(plus.fetchSemanticsNode().boundsInRoot.top)
        runOnIdle { state.state.hasFocus = false }
        assertInline()
        runOnIdle { state.state.text.update("Draft", true) }
        assertThat(editor.fetchSemanticsNode().boundsInRoot.bottom).isAtMost(plus.fetchSemanticsNode().boundsInRoot.top)
    }

    @Test
    fun `recording starts and stops in the toolbar without adding a second waveform`() = runAndroidComposeUiTest {
        val voice = androidx.compose.runtime.mutableStateOf<VoiceMessageState>(VoiceMessageState.Idle)
        val state = aTextEditorStateMarkdown() as TextEditorState.Markdown
        setTextComposer("", MessageComposerMode.Normal, draftContent = {}, state = state, voice = { voice.value })
        val editor = onNodeWithTag("text_editor", useUnmergedTree = true)
        val plus = onNodeWithContentDescription(getString(R.string.rich_text_editor_a11y_add_attachment))
        val y = plus.fetchSemanticsNode().boundsInRoot.center.y
        runOnIdle { voice.value = VoiceMessageState.Recording(kotlin.time.Duration.ZERO, kotlinx.collections.immutable.persistentListOf(0.8f)) }
        editor.assertDoesNotExist()
        val cancel = onNodeWithContentDescription(getString(CommonStrings.a11y_delete))
        assertThat(cancel.fetchSemanticsNode().boundsInRoot.center.y).isWithin(1f).of(y)
        runOnIdle { voice.value = VoiceMessageState.Idle }
        editor.assertIsDisplayed()
    }

    private fun AndroidComposeUiTest<ComponentActivity>.setTextComposer(
        text: String,
        composerMode: MessageComposerMode,
        onVoiceRecorderEvent: (VoiceMessageRecorderEvent) -> Unit = {},
        draftContent: (@Composable () -> Unit)? = null,
        state: TextEditorState = aTextEditorStateMarkdown(initialText = text, initialFocus = true),
        onCancelToolbarRecording: (() -> Unit)? = null,
        voice: () -> VoiceMessageState = { VoiceMessageState.Idle },
    ) {
        setContent {
            TextComposer(
                modifier = if (draftContent == null) Modifier else Modifier.height(IntrinsicSize.Min),
                state = state,
                voiceMessageState = voice(),
                composerMode = composerMode,
                draftContent = draftContent,
                onCancelToolbarRecording = if (voice() is VoiceMessageState.Recording) ({}) else onCancelToolbarRecording,
                onRequestFocus = {},
                onSendMessage = {},
                onResetComposerMode = {},
                onAddAttachment = {},
                onDismissTextFormatting = {},
                onVoiceRecorderEvent = onVoiceRecorderEvent,
                onVoicePlayerEvent = {},
                onSendVoiceMessage = {},
                onDeleteVoiceMessage = {},
                onError = {},
                onTyping = {},
                onReceiveSuggestion = {},
                onSelectRichContent = null,
                resolveMentionDisplay = { _, _ -> TextDisplay.Plain },
                resolveAtRoomMentionDisplay = { TextDisplay.Plain },
            )
        }
    }
}

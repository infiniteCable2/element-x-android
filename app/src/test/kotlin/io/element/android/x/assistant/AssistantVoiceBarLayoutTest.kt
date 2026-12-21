/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

@file:OptIn(ExperimentalTestApi::class)

package io.element.android.x.assistant

import android.app.Application
import android.graphics.Region
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.callnative.impl.AssistantVoiceCaption
import io.element.android.features.callnative.impl.TalkActivity
import io.element.android.features.callnative.impl.TalkInputOutcome
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.tests.testutils.setSafeContent
import io.element.android.x.R
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(application = Application::class, qualifiers = "w360dp-h700dp")
class AssistantVoiceBarLayoutTest : RobolectricTest() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `live user text is corrected in place and the final text survives a cancelled continuation`() = runAndroidComposeUiTest {
        val captions = mutableStateOf(emptyList<AssistantVoiceCaption>())
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                AssistantVoiceBar(
                    state = AssistantVoiceState(AssistantVoicePhase.Connected),
                    captions = captions.value,
                    onMute = {},
                    onHangUp = {},
                    onHide = {},
                    animateBand = false,
                )
            }
        }
        fun partial(text: String) = AssistantVoiceCaption(-1, AssistantVoiceCaption.Role.User, text, provisional = true)
        val final = AssistantVoiceCaption(1, AssistantVoiceCaption.Role.User, "Heute sind es fünfzehn Grad.")
        runOnIdle { captions.value = listOf(partial("Heute sind es fünf")) }
        onNodeWithText("Heute sind es fünf").assertIsDisplayed()
        runOnIdle { captions.value = listOf(partial("Heute sind es fünfzehn")) }
        onNodeWithText("Heute sind es fünf").assertDoesNotExist()
        onNodeWithText("Heute sind es fünfzehn").assertIsDisplayed()
        runOnIdle { captions.value = listOf(final) }
        onNodeWithText("Heute sind es fünfzehn").assertDoesNotExist()
        onNodeWithText(final.text).assertIsDisplayed()
        runOnIdle { captions.value = listOf(final, partial("Und")) }
        onNodeWithText("Und").assertIsDisplayed()
        runOnIdle { captions.value = listOf(final) }
        onNodeWithText("Und").assertDoesNotExist()
        onNodeWithText(final.text).assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `hold fires before release and dragging or cancellation cancels the pending hold`() = runAndroidComposeUiTest {
        var taps = 0
        var holds = 0
        var moved = false
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                AssistantDot(
                    avatar = null,
                    phase = null,
                    actionLabel = "Talk",
                    onTap = { taps++ },
                    onHold = { holds++ },
                    holdLabel = "Open chat",
                    onDrag = { moved = true },
                )
            }
        }
        val point = onNodeWithContentDescription("Talk")
        point.performTouchInput {
            down(center)
            up()
        }
        point.performTouchInput { down(center) }
        mainClock.advanceTimeBy(1000)
        runOnIdle { assertThat(holds).isEqualTo(1) }
        point.performTouchInput { up() }
        point.performTouchInput {
            down(center)
            moveBy(Offset(40.dp.toPx(), 0f))
        }
        mainClock.advanceTimeBy(1000)
        point.performTouchInput { up() }
        point.performTouchInput { down(center); cancel() }
        mainClock.advanceTimeBy(1000)
        runOnIdle {
            assertThat(taps).isEqualTo(1)
            assertThat(holds).isEqualTo(1)
            assertThat(moved).isTrue()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `the status card keeps open chat available only on the unlocked screen`() = runAndroidComposeUiTest {
        val locked = mutableStateOf(false)
        var opened = 0
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                AssistantVoiceStatusCard(
                    state = AssistantVoiceState(AssistantVoicePhase.OpenChat, assistantName = "Avery"),
                    lockscreen = locked.value,
                    transparency = 0,
                    onOpenChat = { opened++ },
                )
            }
        }
        val context = requireNotNull(activity)
        val openChat = onNodeWithText(context.getString(R.string.screen_assistant_chat_open))
        onNodeWithText("Avery").assertIsDisplayed()
        openChat.assertIsDisplayed().performClick()
        runOnIdle {
            assertThat(opened).isEqualTo(1)
            locked.value = true
        }
        openChat.assertDoesNotExist()
        onNodeWithText("Avery").assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `dot text and controls keep separate rounded touch regions and the text scroll position`() = runAndroidComposeUiTest {
        val panels = mutableStateOf(AssistantOverlayPanels.start(AssistantOverlayOptions(
            openControlsOnStart = false, textOnStart = AssistantOverlayOptions.TextOnStart.AlongsideDot,
        )))
        val orientation = mutableStateOf(AssistantOverlayOptions.Orientation.Horizontal)
        val position = AssistantDotPosition()
        var chatOpens = 0
        val pendingCaptions = (1L..20L).map { AssistantVoiceCaption(it, AssistantVoiceCaption.Role.User, "Sentence $it") }
        val frame = mutableStateOf(
            AssistantVoiceOverlayState.Presentation(voice = AssistantVoiceState(AssistantVoicePhase.Connected, assistantName = "Avery")),
        )
        val touchable = mutableMapOf<DotPart, AssistantTouchablePanel>()
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                AssistantDotSession(
                    frame = frame.value, panels = panels.value, orientation = orientation.value, position = position,
                    avatar = null, transparency = 0,
                    onToggleControls = { panels.value = panels.value.toggleControls() },
                    onToggleText = { panels.value = panels.value.toggleText() },
                    onMute = {}, onToggleAudio = null, onHangUp = {}, confirmation = null,
                    onOpenChat = { chatOpens++ },
                    onBounds = { part, panel -> if (panel == null) touchable.remove(part) else touchable[part] = panel },
                    modifier = Modifier.fillMaxSize().padding(8.dp),
                )
            }
        }
        val context = requireNotNull(activity)
        val dot = onNodeWithContentDescription(context.getString(AssistantVoicePhase.Connected.label()))
        fun assertAvatarAtControlsEdge() {
            val avatar = dot.fetchSemanticsNode().boundsInWindow
            val panel = touchable.getValue(DotPart.Controls)
            assertThat(avatar.right).isWithin(1f).of(panel.bounds.right)
            if (orientation.value == AssistantOverlayOptions.Orientation.Vertical) {
                assertThat(avatar.bottom).isWithin(1f).of(panel.bounds.bottom)
            } else {
                assertThat(avatar.top).isWithin(1f).of(panel.bounds.top)
            }
            assertThat(avatar.width).isWithin(1f).of(avatar.height)
            assertThat(panel.cornerRadiusPx).isWithin(1f).of(avatar.width / 2f)
        }

        val identity = onNodeWithText("Avery")
        val status = onNodeWithText(context.getString(AssistantVoicePhase.Connected.label()))
        val middle = onNodeWithText(pendingCaptions[6].text)
        val region = Region()
        val anchor = runOnIdle {
            assertThat(touchable.keys).containsExactly(DotPart.Dot)
            frame.value = frame.value.copy(captions = pendingCaptions)
            touchable.getValue(DotPart.Dot).bounds
        }
        onNode(hasScrollAction()).performScrollToIndex(6)
        middle.assertIsDisplayed()
        runOnIdle { assertThat(touchable.keys).containsExactly(DotPart.Dot, DotPart.Transcript) }
        dot.performClick()
        identity.assertIsDisplayed()
        status.assertIsDisplayed()
        assertAvatarAtControlsEdge()
        assertThat(identity.fetchSemanticsNode().boundsInRoot.right).isAtMost(dot.fetchSemanticsNode().boundsInRoot.left)
        assertThat(status.fetchSemanticsNode().boundsInRoot.top).isGreaterThan(identity.fetchSemanticsNode().boundsInRoot.top)
        runOnIdle {
            assertThat(touchable.keys).containsExactly(DotPart.Controls, DotPart.Transcript)
            assertThat(touchable.getValue(DotPart.Controls).bounds.right).isEqualTo(anchor.right)
            assertThat(touchable.getValue(DotPart.Transcript).bounds.bottom).isLessThan(anchor.top)
            region.setAssistantTouchablePanels(touchable.values)
            for (panel in touchable.values) {
                val bounds = panel.bounds
                assertThat(region.contains(bounds.center.x.toInt(), bounds.center.y.toInt())).isTrue()
                assertThat(region.contains(bounds.left.toInt() + 1, bounds.top.toInt() + 1)).isFalse()
            }
        }
        dot.performClick()
        middle.assertIsDisplayed()
        runOnIdle {
            assertThat(touchable.keys).containsExactly(DotPart.Dot, DotPart.Transcript)
            assertThat(touchable.getValue(DotPart.Dot).bounds).isEqualTo(anchor)
            orientation.value = AssistantOverlayOptions.Orientation.Vertical
        }
        dot.performClick()
        identity.assertIsDisplayed()
        status.assertIsDisplayed()
        assertAvatarAtControlsEdge()
        val avatarBounds = dot.fetchSemanticsNode().boundsInWindow
        val nameBounds = identity.fetchSemanticsNode().boundsInWindow
        val statusBounds = status.fetchSemanticsNode().boundsInWindow
        assertThat(nameBounds.bottom).isAtMost(avatarBounds.top)
        assertThat(statusBounds.top).isAtLeast(nameBounds.bottom)
        assertThat(nameBounds.center.x).isWithin(1f).of(avatarBounds.center.x)
        assertThat(statusBounds.center.x).isWithin(1f).of(avatarBounds.center.x)
        runOnIdle {
            assertThat(touchable.keys).containsExactly(DotPart.Controls, DotPart.Transcript)
            val controls = touchable.getValue(DotPart.Controls).bounds
            assertThat(controls.width).isWithin(1f).of(avatarBounds.width)
            assertThat(controls.right).isEqualTo(anchor.right)
            assertThat(touchable.getValue(DotPart.Transcript).bounds.right).isLessThan(controls.left)
            frame.value = frame.value.copy(voice = frame.value.voice.copy(assistantName = "Persönliche Reiseassistenz"))
        }
        onNodeWithText("Persönliche Reiseassistenz").assertIsDisplayed()
        runOnIdle { assertThat(touchable.getValue(DotPart.Controls).bounds.width).isWithin(1f).of(avatarBounds.width) }
        val hideText = onNodeWithContentDescription(context.getString(R.string.screen_assistant_dot_hide_text))
        val showText = onNodeWithContentDescription(context.getString(R.string.screen_assistant_dot_show_text))
        hideText.assertIsOn().performClick()
        runOnIdle { assertThat(touchable.keys).containsExactly(DotPart.Controls) }
        showText.assertIsOff().performClick()
        runOnIdle { assertThat(touchable.keys).containsExactly(DotPart.Controls, DotPart.Transcript) }
        hideText.assertIsOn().performClick()
        runOnIdle { assertThat(chatOpens).isEqualTo(0) }
        dot.performSemanticsAction(SemanticsActions.OnLongClick)
        runOnIdle { assertThat(chatOpens).isEqualTo(1) }
        dot.performClick()
        runOnIdle {
            assertThat(touchable.keys).containsExactly(DotPart.Dot)
            region.setAssistantTouchablePanels(touchable.values)
            assertThat(region.contains(anchor.center.x.toInt(), anchor.center.y.toInt())).isTrue()
            assertThat(region.contains(1, 1)).isFalse()
            region.setAssistantTouchablePanels(emptyList())
            assertThat(region.isEmpty).isTrue()
            position.beginDrag()
            position.drag(Offset(-75f, -70f), IntOffset(100, 100))
            orientation.value = AssistantOverlayOptions.Orientation.Horizontal
        }
        val interior = runOnIdle { touchable.getValue(DotPart.Dot).bounds }
        dot.performClick()
        assertThat(dot.fetchSemanticsNode().boundsInWindow.left).isWithin(1f).of(interior.left)
        assertThat(onNodeWithText("Persönliche Reiseassistenz").fetchSemanticsNode().boundsInWindow.left).isAtLeast(interior.right)
        runOnIdle { orientation.value = AssistantOverlayOptions.Orientation.Vertical }
        assertThat(onNodeWithText("Persönliche Reiseassistenz").fetchSemanticsNode().boundsInWindow.top).isAtLeast(dot.fetchSemanticsNode().boundsInWindow.bottom)
        dot.performClick()
        runOnIdle { assertThat(touchable.getValue(DotPart.Dot).bounds).isEqualTo(interior) }
    }

    @Test
    fun `collapsed dot exposes the repeat instruction and still opens its controls`() = runAndroidComposeUiTest {
        val repeat = mutableStateOf(false)
        var clicked = false
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                AssistantDot(
                    avatar = null,
                    phase = AssistantVoicePhase.Connected,
                    actionLabel = "Open controls",
                    onTap = { clicked = true },
                    onDrag = {},
                    repeatSpeech = repeat.value,
                )
            }
        }
        val prompt = requireNotNull(activity).getString(R.string.screen_assistant_repeat_speech)
        onNodeWithContentDescription(prompt).assertDoesNotExist()
        runOnIdle { repeat.value = true }
        onNodeWithContentDescription(prompt).assertIsDisplayed().performClick()
        runOnIdle {
            assertThat(clicked).isTrue()
            repeat.value = false
        }
        onNodeWithContentDescription(prompt).assertDoesNotExist()
    }

    @Test
    fun `caption text is immediate and only audible output allows automatic following`() = runAndroidComposeUiTest {
        val full = (1L..18L).map { sequence ->
            AssistantVoiceCaption(sequence, AssistantVoiceCaption.Role.Assistant, "Sentence $sequence. Here is a second line for the transcript.")
        }
        val captions = mutableStateOf(full.take(1))
        val spoken = mutableStateOf<Long?>(null)
        val audio = mutableStateOf(true)
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                AssistantVoiceBar(
                    state = AssistantVoiceState(AssistantVoicePhase.Connected),
                    captions = captions.value,
                    onMute = {},
                    onHangUp = {},
                    onHide = {},
                    maxTranscriptHeight = 120.dp,
                    audioOutputEnabled = audio.value,
                    spokenCaptionSequence = spoken.value,
                )
            }
        }
        onNodeWithText(full.first().text).assertIsDisplayed()
        runOnIdle {
            spoken.value = 1L
            captions.value = full
        }
        onNodeWithText(full.first().text).assertIsDisplayed()
        onNodeWithText(full.last().text).assertIsNotDisplayed()
        runOnIdle { spoken.value = 9L }
        onNodeWithText(full[8].text).assertIsDisplayed()
        onNodeWithText(full.last().text).assertIsNotDisplayed()

        runOnIdle { audio.value = false }
        onNodeWithText(full[8].text).assertIsDisplayed()
        onNodeWithText(full.last().text).assertIsNotDisplayed()
        val next = AssistantVoiceCaption(19, AssistantVoiceCaption.Role.Assistant, "A new sentence while reading earlier text.")
        runOnIdle {
            captions.value = full + next
            spoken.value = next.sequence
        }
        onNodeWithText(full[8].text).assertIsDisplayed()
        onNodeWithText(next.text).assertIsNotDisplayed()
        onNode(hasScrollAction()).performScrollToIndex(full.size)
        onNodeWithText(next.text).assertIsDisplayed()

        runOnIdle { audio.value = true }
        onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 500) }
        val last = AssistantVoiceCaption(20, AssistantVoiceCaption.Role.Assistant, "A further spoken sentence.")
        runOnIdle {
            captions.value = full + next + last
            spoken.value = last.sequence
        }
        onNodeWithText(last.text).assertIsNotDisplayed()

        // Reaching the end by hand must not reactivate a stale audio cue.
        onNode(hasScrollAction()).performScrollToIndex(full.size + 1)
        onNodeWithText(last.text).assertIsDisplayed()
        runOnIdle { spoken.value = 9L }
        onNodeWithText(last.text).assertIsDisplayed()
        val follow = requireNotNull(activity).getString(R.string.screen_assistant_voice_resume_following)
        onNodeWithText(follow).performClick()
        onNodeWithText(full[8].text).assertIsDisplayed()
    }

    @Test
    fun `speaker and microphone are separate controls in both overlay sizes`() = runAndroidComposeUiTest {
        val compact = mutableStateOf(false)
        val output = mutableStateOf<Boolean?>(null)
        val changing = mutableStateOf(false)
        var micPresses = 0
        var speakerPresses = 0
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                AssistantVoiceBar(
                    state = AssistantVoiceState(AssistantVoicePhase.Connected),
                    captions = emptyList(),
                    onMute = { micPresses++ },
                    onHangUp = {},
                    onHide = {},
                    compact = compact.value,
                    audioOutputEnabled = output.value,
                    onToggleAudioOutput = if (changing.value) null else ({ speakerPresses++ }),
                )
            }
        }
        val context = requireNotNull(activity)
        val speakerOn = context.getString(R.string.screen_assistant_voice_disable_audio)
        val speakerOff = context.getString(R.string.screen_assistant_voice_enable_audio)
        val audioUnavailable = context.getString(R.string.screen_assistant_voice_audio_unavailable)
        val mic = context.getString(R.string.screen_assistant_voice_mute)
        val hangup = context.getString(R.string.screen_assistant_voice_hang_up)
        onNodeWithContentDescription(audioUnavailable).assertIsNotEnabled()
        val initialControl = onNodeWithContentDescription(hangup).fetchSemanticsNode().boundsInRoot.left
        onNodeWithContentDescription(mic).performClick()
        runOnIdle { compact.value = true }
        onNodeWithContentDescription(audioUnavailable).assertIsNotEnabled()
        assertThat(onNodeWithContentDescription(hangup).fetchSemanticsNode().boundsInRoot.left).isEqualTo(initialControl)
        runOnIdle { output.value = true }
        onNodeWithContentDescription(speakerOn).assertExists()
        runOnIdle { compact.value = false }
        onNodeWithContentDescription(speakerOn).performClick()
        runOnIdle {
            assertThat(speakerPresses).isEqualTo(1)
            assertThat(micPresses).isEqualTo(1)
            output.value = false
            changing.value = true
            compact.value = true
        }
        onNodeWithContentDescription(speakerOff).assertIsNotEnabled()
        onNodeWithContentDescription(mic).performClick()
        runOnIdle {
            assertThat(micPresses).isEqualTo(2)
            changing.value = false
        }
        onNodeWithContentDescription(speakerOff).performClick()
        runOnIdle { assertThat(speakerPresses).isEqualTo(2) }
    }

    @Test
    fun `holding the header moves the whole overlay in both sizes`() = runAndroidComposeUiTest {
        val position = AssistantOverlayPosition()
        val compact = mutableStateOf(true)
        var panelTop = 0.dp
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                val density = LocalDensity.current
                AssistantOverlayPlacement(position = position, modifier = Modifier.fillMaxSize()) { panelModifier, limit, move ->
                    AssistantVoiceBar(
                        state = AssistantVoiceState(AssistantVoicePhase.Connected),
                        captions = emptyList(),
                        onMute = {},
                        onHangUp = {},
                        onHide = {},
                        compact = compact.value,
                        onMove = move,
                        maxTranscriptHeight = limit,
                        modifier = panelModifier.onGloballyPositioned {
                            panelTop = with(density) { it.positionInRoot().y.toDp() }
                        },
                    )
                }
            }
        }
        val header = onNodeWithContentDescription(requireNotNull(activity).getString(R.string.a11y_assistant_move))
        val initialTop = runOnIdle { panelTop.value }
        header.performTouchInput {
            down(center)
            moveBy(Offset(0f, -50.dp.toPx()))
            up()
        }
        runOnIdle { assertThat(panelTop.value).isWithin(1f).of(initialTop) }
        header.performTouchInput { down(center) }
        mainClock.advanceTimeBy(600)
        header.performTouchInput {
            moveBy(Offset(0f, -50.dp.toPx()))
            moveBy(Offset(0f, -50.dp.toPx()))
            up()
        }
        runOnIdle {
            assertThat(panelTop.value).isLessThan(initialTop - 70f)
            compact.value = false
        }
        val raisedExpandedTop = runOnIdle { panelTop.value }
        header.performTouchInput { down(center) }
        mainClock.advanceTimeBy(600)
        header.performTouchInput {
            moveBy(Offset(0f, 40.dp.toPx()))
            up()
        }
        runOnIdle {
            assertThat(panelTop.value).isGreaterThan(raisedExpandedTop)
            compact.value = true
            position.reset()
        }
        runOnIdle { assertThat(panelTop.value).isWithin(1f).of(initialTop) }
    }

    @Test
    fun `locked calls can expand and collapse while keeping the transcript private`() = runAndroidComposeUiTest {
        val compact = mutableStateOf(true)
        val caption = AssistantVoiceCaption(1, AssistantVoiceCaption.Role.Assistant, "Sample private transcript")
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                AssistantVoiceBar(
                    state = AssistantVoiceState(
                        phase = AssistantVoicePhase.Connected,
                        assistantName = "Avery",
                        inputOutcome = TalkInputOutcome("capture", TalkInputOutcome.Scope.CAPTURE, TalkInputOutcome.Outcome.REJECTED, null),
                    ),
                    captions = listOf(caption),
                    onMute = {},
                    onHangUp = {},
                    onHide = { compact.value = true },
                    compact = compact.value,
                    onExpand = { compact.value = false },
                    lockscreen = true,
                    onMove = { true },
                )
            }
        }
        val context = requireNotNull(activity)
        val expand = context.getString(R.string.screen_assistant_voice_expand)
        val hide = context.getString(R.string.screen_assistant_voice_hide)
        val move = context.getString(R.string.a11y_assistant_move)
        assertThat(onNodeWithContentDescription(move).fetchSemanticsNode().boundsInRoot.right)
            .isAtMost(onNodeWithContentDescription(expand).fetchSemanticsNode().boundsInRoot.left)
        onNodeWithContentDescription(expand).performClick()
        onNodeWithContentDescription(hide).assertExists()
        assertThat(onNodeWithContentDescription(move).fetchSemanticsNode().boundsInRoot.right)
            .isAtMost(onNodeWithContentDescription(hide).fetchSemanticsNode().boundsInRoot.left)
        onNodeWithContentDescription(context.getString(R.string.screen_assistant_voice_hang_up)).assertExists()
        onNodeWithText("Avery").assertDoesNotExist()
        onNodeWithText(caption.text).assertDoesNotExist()
        onNodeWithText(context.getString(R.string.screen_assistant_outcome_rejected)).assertDoesNotExist()
        onNodeWithContentDescription(hide).performClick()
        onNodeWithContentDescription(expand).assertExists()
    }

    @Test
    fun `compact is one row and expansion grows with the current transcript`() = runAndroidComposeUiTest {
        val compact = mutableStateOf(false)
        val talk = TalkActivity(
            TalkActivity.Connection.READY,
            TalkActivity.Input(TalkActivity.InputPhase.LISTENING, true, 0, null, null),
            TalkActivity.Work(0, 0, 0),
            TalkActivity.Output(0, TalkActivity.OutputState.IDLE, null),
        )
        val voice = mutableStateOf(AssistantVoiceState(AssistantVoicePhase.Connected, assistantName = "Avery", activity = talk))
        val caption = AssistantVoiceCaption(1, AssistantVoiceCaption.Role.User, "How long does it take?")
        val captions = mutableStateOf(listOf(caption))
        var panelHeight = 0.dp
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    val density = LocalDensity.current
                    AssistantVoiceBar(
                        state = voice.value,
                        captions = captions.value,
                        onMute = {},
                        onHangUp = {},
                        onHide = { compact.value = true },
                        compact = compact.value,
                        onExpand = { compact.value = false },
                        modifier = Modifier.onGloballyPositioned { panelHeight = with(density) { it.size.height.toDp() } },
                    )
                }
            }
        }
        val hide = requireNotNull(activity).getString(R.string.screen_assistant_voice_hide)
        val expand = requireNotNull(activity).getString(R.string.screen_assistant_voice_expand)
        val initialHeight = runOnIdle { panelHeight.value }
        onNodeWithContentDescription(hide).performClick()
        onNodeWithText("Avery").assertExists()
        onNodeWithText(requireNotNull(activity).getString(R.string.screen_assistant_voice_ready)).assertExists()
        onNodeWithText(caption.text).assertDoesNotExist()
        runOnIdle {
            assertThat(panelHeight.value).isWithin(1f).of(48f)
            voice.value = voice.value.copy(activity = talk.copy(work = TalkActivity.Work(1, 0, 1)))
            captions.value = listOf(caption) + (2L..14L).map {
                AssistantVoiceCaption(it, AssistantVoiceCaption.Role.Assistant, "This line adds another piece of the answer.")
            }
        }
        onNodeWithText(requireNotNull(activity).getString(R.string.screen_assistant_compact_working)).assertExists()
        onNodeWithContentDescription(expand).performClick()
        onNodeWithText(requireNotNull(activity).getString(R.string.screen_assistant_compact_working)).assertExists()
        val expandedHeight = runOnIdle { panelHeight.value }
        assertThat(expandedHeight).isGreaterThan(initialHeight + 100f)

    }

    @Test
    fun `only expanded Talk processing shows activity in the transcript before a caption arrives`() = runAndroidComposeUiTest {
        val compact = mutableStateOf(false)
        val ready = TalkActivity(
            TalkActivity.Connection.READY,
            TalkActivity.Input(TalkActivity.InputPhase.LISTENING, true, 0, null, null),
            TalkActivity.Work(0, 0, 0),
            TalkActivity.Output(0, TalkActivity.OutputState.IDLE, null),
        )
        val talk = mutableStateOf(ready)
        val captions = mutableStateOf(emptyList<AssistantVoiceCaption>())
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                AssistantVoiceBar(
                    state = AssistantVoiceState(AssistantVoicePhase.Connected, activity = talk.value),
                    captions = captions.value,
                    onMute = {},
                    onHangUp = {},
                    onHide = { compact.value = true },
                    onExpand = { compact.value = false },
                    compact = compact.value,
                    animateBand = false,
                )
            }
        }
        val context = requireNotNull(activity)
        val indicator = onNodeWithText(context.getString(R.string.screen_assistant_response_preparing))
        indicator.assertDoesNotExist()
        runOnIdle {
            talk.value = ready.copy(output = TalkActivity.Output(1, TalkActivity.OutputState.PREPARING, TalkActivity.OutputPurpose.GREETING))
        }
        indicator.assertDoesNotExist()
        runOnIdle { talk.value = ready.copy(work = TalkActivity.Work(0, 0, 1)) }
        indicator.assertIsDisplayed()
        onNodeWithContentDescription(context.getString(R.string.screen_assistant_voice_hide)).performClick()
        indicator.assertDoesNotExist()
        onNodeWithContentDescription(context.getString(R.string.screen_assistant_voice_expand)).performClick()
        indicator.assertIsDisplayed()
        runOnIdle {
            talk.value = talk.value.copy(output = TalkActivity.Output(1, TalkActivity.OutputState.STREAMING, TalkActivity.OutputPurpose.WAITING))
        }
        onNodeWithText(context.getString(R.string.screen_assistant_compact_working)).assertExists()
        indicator.assertIsDisplayed()
        val answer = AssistantVoiceCaption(1, AssistantVoiceCaption.Role.Assistant, "The first line of the answer.")
        runOnIdle { captions.value = listOf(answer) }
        onNodeWithText(answer.text).assertIsDisplayed()
        indicator.assertDoesNotExist()
        runOnIdle {
            talk.value = talk.value.copy(output = TalkActivity.Output(1, TalkActivity.OutputState.STREAMING, TalkActivity.OutputPurpose.SPEECH))
        }
        onNodeWithText(context.getString(R.string.screen_assistant_compact_replying)).assertExists()
        indicator.assertDoesNotExist()
        runOnIdle { talk.value = ready }
        onNodeWithText(context.getString(R.string.screen_assistant_voice_ready)).assertExists()
        // Work for the next request can reach the phone before its user caption.
        runOnIdle { talk.value = ready.copy(work = TalkActivity.Work(0, 0, 1)) }
        onNodeWithText(answer.text).assertIsDisplayed()
        indicator.assertIsDisplayed()
        val nextAnswer = AssistantVoiceCaption(2, AssistantVoiceCaption.Role.Assistant, "The second answer without a user caption.")
        runOnIdle { captions.value = listOf(answer, nextAnswer) }
        onNodeWithText(nextAnswer.text).assertIsDisplayed()
        indicator.assertDoesNotExist()
    }
}

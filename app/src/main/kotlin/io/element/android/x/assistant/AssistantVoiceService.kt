/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.impl.AssistantConsoleBindings
import io.element.android.features.assistant.impl.AssistantConsoleNavigation
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.core.extensions.runCatchingExceptions
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions
import io.element.android.libraries.preferences.api.store.AssistantVoiceOptions
import io.element.android.x.di.AppBindings
import io.element.android.services.appnavstate.api.ROOM_OPENED_FROM_ASSISTANT_DOT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import io.element.android.features.assistant.impl.R as AssistantStrings

class AssistantVoiceService : VoiceInteractionService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeWordJob: Job? = null
    private var dotJob: Job? = null

    override fun onReady() {
        super.onReady()
        if (!serviceScope.isActive) return
        activeService = this
        setDisabledShowContext(VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
        if (wakeWordJob?.isActive != true) {
            wakeWordJob = serviceScope.launch { AssistantWakeWord.run(this@AssistantVoiceService) { activeService === this@AssistantVoiceService } }
        }
        if (dotJob?.isActive != true) {
            val controller = bindings<AppBindings>().assistantVoiceController()
            dotJob = serviceScope.launch {
                showAssistantIdleDot(controller) { chat, action ->
                    if (activeService !== this@AssistantVoiceService) return@showAssistantIdleDot
                    when (action) {
                        AssistantOverlayOptions.Action.None -> return@showAssistantIdleDot
                        AssistantOverlayOptions.Action.Chat -> {
                            val request = WakeWordInvocation(UUID.randomUUID().toString(), chat, SystemClock.elapsedRealtime() + 3_000)
                            pendingChatOpen = request
                            runCatching { showSession(Bundle().apply { putString(OPEN_CHAT_TOKEN, request.token) }, 0) }
                                .onFailure { pendingChatOpen = null }
                            return@showAssistantIdleDot
                        }
                        AssistantOverlayOptions.Action.Conversation -> Unit
                    }
                    val current = controller.activeAttempt.value
                    if (current != null) {
                        if (controller.canReopen(current)) reopen(current)
                    } else {
                        val invocation = WakeWordInvocation(UUID.randomUUID().toString(), chat, SystemClock.elapsedRealtime() + 3_000)
                        pendingIdleDot = invocation
                        runCatching {
                            showSession(Bundle().apply { putString(IDLE_DOT_TOKEN, invocation.token) }, 0)
                        }.onFailure { pendingIdleDot = null }
                    }
                }
            }
        }
    }

    override fun onShutdown() {
        releaseAssistant()
        super.onShutdown()
    }

    override fun onDestroy() {
        releaseAssistant()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun releaseAssistant() {
        wakeWordJob?.cancel()
        dotJob?.cancel()
        if (activeService !== this) return
        activeService = null
        pendingWakeWord = null
        pendingChatOpen = null
        pendingIdleDot = null
        bindings<AppBindings>().assistantVoiceController().onAssistantRoleLost()
    }

    companion object {
        private const val WAKE_WORD_TOKEN = "wakeWordToken"
        private const val RESUME_ATTEMPT = "resumeAttempt"
        internal const val OPEN_CHAT_TOKEN = "assistantOpenChatToken"
        private var pendingChatOpen: WakeWordInvocation? = null
        private const val IDLE_DOT_TOKEN = "idleDotToken"
        private var activeService: AssistantVoiceService? = null
        private var pendingWakeWord: WakeWordInvocation? = null
        private var pendingIdleDot: WakeWordInvocation? = null

        internal fun activateFromWakeWord(chat: AssistantChat): Boolean {
            val service = activeService ?: return false
            val invocation = WakeWordInvocation(UUID.randomUUID().toString(), chat, SystemClock.elapsedRealtime() + 3_000)
            pendingWakeWord = invocation
            return runCatching {
                service.showSession(Bundle().apply { putString(WAKE_WORD_TOKEN, invocation.token) }, 0)
            }.onFailure { pendingWakeWord = null }.isSuccess
        }

        internal fun reopen(attemptId: String) {
            activeService?.showSession(Bundle().apply { putString(RESUME_ATTEMPT, attemptId) }, 0)
        }

        internal fun resumeAttempt(args: Bundle?): String? = args?.getString(RESUME_ATTEMPT)
        internal fun consumeChatOpen(args: Bundle): AssistantChat? {
            val pending = pendingChatOpen ?: return null
            if (args.getString(OPEN_CHAT_TOKEN) != pending.token) return null
            pendingChatOpen = null
            return pending.chat.takeIf { SystemClock.elapsedRealtime() < pending.deadline }
        }

        internal fun consumeIdleDot(args: Bundle?): AssistantChat? {
            val pending = pendingIdleDot ?: return null
            if (args?.getString(IDLE_DOT_TOKEN) != pending.token) return null
            pendingIdleDot = null
            return pending.chat.takeIf { SystemClock.elapsedRealtime() < pending.deadline }
        }

        internal fun consumeWakeWord(args: Bundle?): AssistantChat? {
            val pending = pendingWakeWord ?: return null
            if (SystemClock.elapsedRealtime() >= pending.deadline) {
                pendingWakeWord = null
                return null
            }
            if (args?.getString(WAKE_WORD_TOKEN) != pending.token) return null
            pendingWakeWord = null
            return pending.chat
        }

        private data class WakeWordInvocation(val token: String, val chat: AssistantChat, val deadline: Long)
    }
}

/** Android requires this metadata component. MatrixRTC owns the microphone for assistant calls. */
class AssistantVoiceRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        listener.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onStopListening(listener: Callback) = Unit

    override fun onCancel(listener: Callback) = Unit
}

class AssistantVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        val controller = bindings<AppBindings>().assistantVoiceController()
        return AssistantVoiceSession(this, controller)
    }
}

private class AssistantVoiceSession(
    private val service: Context,
    private val controller: AssistantVoiceController,
) : VoiceInteractionSession(service) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val owner = SessionViewOwner()
    private var shown by mutableStateOf(false)
    private var displayedAttempt by mutableStateOf<String?>(null)
    private var lockscreenSurface by mutableStateOf(false)
    private val panelPosition = AssistantOverlayPosition()
    private var showGeneration = 0L
    private var contentView: View? = null
    private val touchablePanels = mutableMapOf<DotPart, AssistantTouchablePanel>()

    override fun onCreateContentView(): View = ComposeView(service).apply {
        contentView = this
        setViewTreeLifecycleOwner(owner)
        setViewTreeSavedStateRegistryOwner(owner)
        setContent {
            val presentation by controller.presentation.collectAsState()
            val attempt = displayedAttempt ?: return@setContent
            if (presentation.attemptId != attempt) return@setContent
            val state = presentation.voice
            val transparency by controller.transparency.collectAsState(initial = 0)
            val voiceOptions by controller.voiceOptions.collectAsState(initial = AssistantVoiceOptions())
            val compact by controller.compact.collectAsState()
            val pendingChargerStop by controller.toolSurface.chargerStop.collectAsState()
            val chargerStop = pendingChargerStop?.takeIf { it.notificationToken == null }
            val selection by controller.assistantChat.collectAsState(initial = null)
            val surface = presentation.surface(lockscreenSurface)
            LaunchedEffect(attempt, compact, lockscreenSurface, state.phase) {
                if (surface == AssistantOverlaySurface.Hidden) {
                    val current = controller.presentation.value
                    if (displayedAttempt == attempt && current.attemptId == attempt && current.voice.phase == state.phase) hide()
                    return@LaunchedEffect
                }
                keepLockedWindowAwake(lockscreenSurface && state.phase.isOngoing)
                if (state.phase == AssistantVoicePhase.NoSpeech || ((compact || lockscreenSurface) && !state.phase.isOngoing)) {
                    delay(1_400)
                    val current = controller.presentation.value
                    if (displayedAttempt == attempt && current.attemptId == attempt && current.voice.phase == state.phase) hide()
                }
            }
            if (surface == AssistantOverlaySurface.Hidden || surface == AssistantOverlaySurface.Preparing) return@setContent
            ElementTheme(applySystemBarsUpdate = false) {
                if (surface == AssistantOverlaySurface.Dot) {
                    val panels = checkNotNull(presentation.panels)
                    val chat = selection?.takeIf { it.sessionId == presentation.sessionId && it.roomId == presentation.roomId }
                    val attentionInbox = remember(service) { service.bindings<AssistantConsoleBindings>().assistantInbox() }
                    val attention by attentionInbox.state.collectAsState()
                    LaunchedEffect(chat, lockscreenSurface) {
                        if (!lockscreenSurface && chat != null) attentionInbox.refresh(chat.sessionId)
                    }
                    val openRequests = attention.items?.count?.takeIf {
                        !lockscreenSurface && chat != null && attention.target?.account == chat.sessionId && attention.target?.room == chat.roomId
                    } ?: 0
                    key(attempt, chat) {
                        val avatar by produceState<Bitmap?>(null) {
                            value = runCatchingExceptions { chat?.let { controller.loadDotAvatar(it) } }.getOrNull()
                        }
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale * voiceOptions.fontPercent / 100f)) {
                            AssistantDotSession(
                                frame = presentation,
                                panels = panels,
                                orientation = voiceOptions.overlay.orientation,
                                position = controller.dotPosition,
                                avatar = avatar,
                                liveAvatar = { AssistantVideoDot(controller, attempt, state.videoMemberId) },
                                transparency = transparency,
                                onToggleControls = { controller.updatePanels(attempt, AssistantOverlayPanels::toggleControls) },
                                onOpenChat = if (chat != null && !lockscreenSurface) ({ openChat(attempt) }) else null,
                                onToggleText = { controller.updatePanels(attempt, AssistantOverlayPanels::toggleText) },
                                onMute = { controller.toggleMute(attempt) },
                                onToggleAudio = if (state.audioOutput?.changing == false) ({ controller.toggleAudioOutput(attempt) }) else null,
                                onHangUp = { controller.hangUp(attempt) },
                                onBounds = ::updateTouchablePanel,
                                modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(8.dp),
                                confirmation = chargerStop?.let { request ->
                                    {
                                        ChargerStopPrompt(request.deviceKey) { approved ->
                                            controller.toolSurface.answerChargerStop(request, approved)
                                        }
                                    }
                                } ?: chat?.takeIf { openRequests > 0 }?.let { activeChat ->
                                    {
                                        TextButton(onClick = {
                                            AssistantConsoleNavigation.open(service, activeChat.sessionId)
                                            hide()
                                        }) {
                                            Text(if (openRequests == 1) {
                                                stringResource(AssistantStrings.string.screen_assistant_pending_one)
                                            } else {
                                                stringResource(AssistantStrings.string.screen_assistant_pending_many, openRequests)
                                            })
                                        }
                                    }
                                },
                            )
                        }
                    }
                } else if (surface == AssistantOverlaySurface.LockscreenPanel) {
                    AssistantOverlayPlacement(
                        position = panelPosition,
                        modifier = Modifier.fillMaxSize()
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                    ) { panelModifier, transcriptLimit, move ->
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale * voiceOptions.fontPercent / 100f)) {
                            AssistantVoiceBar(
                                state = state,
                                captions = presentation.captions,
                                transparency = transparency,
                                compact = compact,
                                lockscreen = lockscreenSurface,
                                onMove = move,
                                maxTranscriptHeight = transcriptLimit,
                                animateBand = shown,
                                modifier = panelModifier.then(dotTouchBounds(
                                    DotPart.LockscreenPanel,
                                    if (compact) assistantCompactPanelCornerRadius else assistantExpandedPanelCornerRadius,
                                    ::updateTouchablePanel,
                                )),
                                onMute = { controller.toggleMute(attempt) },
                                onHangUp = { controller.hangUp(attempt) },
                                onHide = ::minimizeOrHide,
                                onExpand = { if (displayedAttempt == attempt) controller.setCompact(false) },
                                audioOutputEnabled = state.audioOutput?.available,
                                onToggleAudioOutput = if (state.audioOutput?.changing == false) ({ controller.toggleAudioOutput(attempt) }) else null,
                                spokenCaptionSequence = presentation.spokenCaptionSequence,
                                toolboxReadOnly = presentation.toolboxReadOnly,
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier.fillMaxSize()
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        val density = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale * voiceOptions.fontPercent / 100f)) {
                            AssistantVoiceStatusCard(
                                state = state,
                                lockscreen = lockscreenSurface,
                                transparency = transparency,
                                onOpenChat = { openChat(attempt) },
                                modifier = dotTouchBounds(DotPart.StatusCard, assistantExpandedPanelCornerRadius, ::updateTouchablePanel),
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        if (args?.containsKey(AssistantVoiceService.OPEN_CHAT_TOKEN) == true) {
            val chat = AssistantVoiceService.consumeChatOpen(args)
            val generation = ++showGeneration
            scope.launch {
                val current = controller.chatToOpen()
                if (showGeneration != generation) return@launch
                if (chat != null && current?.hasSameConfirmedAssistantAs(chat) == true) launchRoom(current)
                hide()
            }
            return
        }
        val wakeWordChat = AssistantVoiceService.consumeWakeWord(args)
        val idleDotChat = AssistantVoiceService.consumeIdleDot(args)
        val resumeAttempt = AssistantVoiceService.resumeAttempt(args)
        val currentAttempt = controller.activeAttempt.value
        val canResume = currentAttempt?.let(controller::canReopen) == true
        lockscreenSurface = !controller.isDeviceUnlocked()
        if (when {
                lockscreenSurface -> currentAttempt != null || resumeAttempt != null || wakeWordChat?.wakeWordWhileLocked != true
                resumeAttempt != null -> resumeAttempt != currentAttempt || !canResume
                currentAttempt != null && !canResume -> true
                else -> wakeWordChat == null && idleDotChat == null && !isTrustedAssistantInvocation(showFlags)
            }
        ) {
            invalidateSurface()
            hide()
            return
        }
        val attempt = currentAttempt ?: controller.prepare(
            wakeWordChat ?: idleDotChat,
            initiallyCompact = lockscreenSurface,
            fromWakeWord = wakeWordChat != null,
        ) ?: return
        displayedAttempt = attempt
        shown = true
        controller.setWindowVisible(this, true)
        val generation = ++showGeneration
        if (currentAttempt == null) panelPosition.reset()
        controller.setCompact(lockscreenSurface)
        controller.toolSurface.bind(this, onAppOpened = { if (displayedAttempt == attempt) collapseControls(attempt) }) {
            shown && displayedAttempt == attempt && window?.window?.decorView?.isShown == true
        }
        window?.window?.apply {
            setGravity(Gravity.BOTTOM)
            // Keep Compose's measurement constraints independent of the last visible panel height.
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            @Suppress("DEPRECATION")
            if (lockscreenSurface) {
                addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            } else {
                clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            }
            addFlags(
                WindowManager.LayoutParams.FLAG_SECURE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            )
        }
        keepLockedWindowAwake(lockscreenSurface)
        if (lockscreenSurface) requestScreenWake(generation)
        // onShow runs before the system makes the voice window visible.
        scope.launch(Dispatchers.Main) {
            if (shown && displayedAttempt == attempt && showGeneration == generation) {
                controller.startPrepared(attempt)
            }
        }
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.setAssistantTouchablePanels(if (shown) touchablePanels.values else emptyList())
    }

    override fun onBackPressed() {
        val pending = controller.toolSurface.chargerStop.value?.takeIf { it.notificationToken == null }
        if (pending != null) controller.toolSurface.answerChargerStop(pending, approved = false) else minimizeOrHide()
    }

    override fun onCloseSystemDialogs() = minimizeOrHide()

    override fun onLockscreenShown() {
        if (!lockscreenSurface) {
            lockscreenSurface = true
            hide()
        }
    }

    override fun onHide() {
        invalidateSurface()
        super.onHide()
    }

    override fun onDestroy() {
        invalidateSurface()
        scope.cancel()
        contentView = null
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        super.onDestroy()
    }

    private fun updateTouchablePanel(part: DotPart, panel: AssistantTouchablePanel?) {
        if (touchablePanels[part] != panel) {
            if (panel == null) touchablePanels.remove(part) else touchablePanels[part] = panel
            contentView?.postInvalidateOnAnimation()
        }
    }

    private fun minimizeOrHide() {
        val attempt = displayedAttempt
        if (attempt != null && controller.activeAttempt.value == attempt) collapseControls(attempt) else hide()
    }

    private fun collapseControls(attempt: String) {
        controller.setCompact(true)
        controller.updatePanels(attempt, AssistantOverlayPanels::closeControls)
    }

    private fun invalidateSurface() {
        keepLockedWindowAwake(false)
        displayedAttempt?.let(controller::discardPrepared)
        displayedAttempt = null
        shown = false
        touchablePanels.clear()
        controller.setWindowVisible(this, false)
        showGeneration++
        controller.toolSurface.unbind(this)
    }

    @Suppress("DEPRECATION")
    private fun keepLockedWindowAwake(enabled: Boolean) {
        val keepOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (enabled) {
            window?.window?.addFlags(keepOn)
        } else {
            window?.window?.clearFlags(keepOn or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
    }

    @Suppress("DEPRECATION")
    private fun requestScreenWake(generation: Long) {
        val power = service.getSystemService(PowerManager::class.java) ?: return
        if (power.isInteractive) return
        val overlayWindow = window?.window ?: return
        val wake = WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        overlayWindow.addFlags(wake)
        scope.launch {
            // Consume the wake request once so a later press of the power button can turn the display off.
            withTimeoutOrNull(3_000) { while (!power.isInteractive) delay(100) }
            if (showGeneration == generation) overlayWindow.clearFlags(wake)
        }
    }

    private fun openChat(attempt: String) {
        scope.launch {
            val chat = controller.chatToOpen() ?: return@launch
            val frame = controller.presentation.value
            if (displayedAttempt != attempt || frame.attemptId != attempt ||
                frame.sessionId != chat.sessionId || frame.roomId != chat.roomId ||
                frame.confirmedAssistantUserId != chat.confirmedAssistantUserId || frame.confirmedAssistantDeviceId != chat.confirmedAssistantDeviceId
            ) return@launch
            launchRoom(chat)
            hide()
        }
    }

    private fun launchRoom(chat: AssistantChat) {
        val intent = service.bindings<AppBindings>().intentProvider()
            .getViewRoomIntent(chat.sessionId, chat.roomId, threadId = null, eventId = null)
            .putExtra(ROOM_OPENED_FROM_ASSISTANT_DOT, true)
        startAssistantActivity(intent)
    }
}

internal fun Region.setAssistantTouchablePanels(panels: Collection<AssistantTouchablePanel>) {
    setEmpty()
    if (panels.isEmpty()) return
    val shape = Path()
    val clip = Region()
    val clipped = Region()
    for ((bounds, cornerRadiusPx) in panels) {
        clip.set(floor(bounds.left).toInt(), floor(bounds.top).toInt(), ceil(bounds.right).toInt(), ceil(bounds.bottom).toInt())
        val radius = cornerRadiusPx.coerceAtMost(minOf(bounds.width, bounds.height) / 2)
        shape.reset()
        shape.addRoundRect(RectF(bounds.left, bounds.top, bounds.right, bounds.bottom), radius, radius, Path.Direction.CW)
        clipped.setPath(shape, clip)
        op(clipped, Region.Op.UNION)
    }
}

internal fun isTrustedAssistantInvocation(showFlags: Int): Boolean {
    val trusted = VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE or VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK
    val appInitiated = VoiceInteractionSession.SHOW_SOURCE_ACTIVITY or VoiceInteractionSession.SHOW_SOURCE_APPLICATION
    return (showFlags and trusted) != 0 && (showFlags and appInitiated) == 0
}

internal class SessionViewOwner : SavedStateRegistryOwner {
    override val lifecycle = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = savedState.savedStateRegistry

    init {
        savedState.performAttach()
        savedState.performRestore(null)
        lifecycle.currentState = Lifecycle.State.RESUMED
    }
}

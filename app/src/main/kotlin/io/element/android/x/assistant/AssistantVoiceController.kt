/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.Manifest
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.ToneGenerator
import android.service.voice.VoiceInteractionService
import androidx.core.content.ContextCompat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.call.api.ElementCallConnection
import io.element.android.call.api.ElementCallController
import io.element.android.call.api.rtc.id.RoomId
import io.element.android.features.call.api.CallAvatarViewport
import io.element.android.features.call.api.CallAvatarViewports
import io.element.android.features.call.api.CurrentCall
import io.element.android.features.call.api.CurrentCallService
import io.element.android.features.callnative.impl.AssistantOpeningAudioResult
import io.element.android.features.callnative.impl.AssistantOpeningAudioSender
import io.element.android.features.callnative.impl.AssistantVoiceAttempt
import io.element.android.features.callnative.impl.AssistantVoicePresentation
import io.element.android.features.callnative.impl.ElementCallControllers
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.di.annotations.AppCoroutineScope
import io.element.android.libraries.di.annotations.ApplicationContext
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.media.MediaSource
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.sessionstorage.api.SessionStore
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** The call belongs to the app, so hiding or recreating the system overlay leaves it running. */
@SingleIn(AppScope::class)
@Inject
class AssistantVoiceController(
    @ApplicationContext private val context: Context,
    @AppCoroutineScope private val scope: CoroutineScope,
    private val preferences: AppPreferencesStore,
    sessions: SessionStore,
    private val lockScreen: LockScreenService,
    private val clients: MatrixClientProvider,
    private val controllers: ElementCallControllers,
    private val avatarViewports: CallAvatarViewports,
    private val currentCall: CurrentCallService,
    internal val toolSurface: AssistantToolSurface,
    private val nodes: AssistantNodeCoordinator,
) {
    private val resolver = AssistantChatResolver(preferences, sessions, lockScreen)
    private val overlay = AssistantVoiceOverlayState()
    internal val presentation = overlay.presentation
    internal val transparency = preferences.getAssistantOverlayTransparencyFlow()
    internal val voiceOptions = preferences.getAssistantVoiceOptionsFlow()
    internal val assistantChat = preferences.getAndroidAssistantChatFlow()
    internal val dotPosition = AssistantDotPosition()
    internal val appLockState = lockScreen.lockState
    private var windowOwner: Any? = null
    private val mutableWindowVisible = MutableStateFlow(false)
    internal val windowVisible = mutableWindowVisible.asStateFlow()
    private val mutableAttempt = MutableStateFlow<String?>(null)
    internal val activeAttempt = mutableAttempt.asStateFlow()
    private val mutableCompact = MutableStateFlow(false)
    internal val compact = mutableCompact.asStateFlow()
    private val callLifecycle = Mutex()
    private data class PreparedAttempt(val id: String, val expectedChat: AssistantChat?, val fromWakeWord: Boolean)
    private var preparedAttempt: PreparedAttempt? = null
    private var callJob: Job? = null
    private var controller: ElementCallController? = null
    private var controllerAttempt: String? = null
    private var avatarViewport: CallAvatarViewport? = null
    private var avatarSize: Pair<Int, Int>? = null

    internal fun avatarLayout(attempt: String, width: Int, height: Int) {
        if (activeAttempt.value != attempt) return
        avatarSize = width to height
        if (controllerAttempt == attempt) avatarViewport?.layout(width, height)
    }

    internal fun avatarFrames(attempt: String, memberId: String) = controller?.takeIf {
        controllerAttempt == attempt && presentation.value.voice.videoMemberId == memberId
    }?.videoFrames(memberId)
    private var voiceAttempt: AssistantVoiceAttempt? = null
    private var audioToggleJob: Job? = null

    internal fun prepare(expectedChat: AssistantChat?, initiallyCompact: Boolean, fromWakeWord: Boolean = expectedChat != null): String? {
        if (activeAttempt.value != null) return null
        val attemptId = UUID.randomUUID().toString()
        avatarSize = null
        overlay.begin(attemptId)
        setCompact(initiallyCompact)
        preparedAttempt = PreparedAttempt(attemptId, expectedChat, fromWakeWord)
        mutableAttempt.value = attemptId
        return attemptId
    }

    internal fun startPrepared(attemptId: String) {
        val prepared = preparedAttempt?.takeIf { it.id == attemptId } ?: return
        preparedAttempt = null
        callJob = scope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
            try {
                // A previous call can still be releasing its MatrixRTC controller after hang-up.
                callLifecycle.withLock {
                    if (activeAttempt.value != attemptId) return@withLock
                    try {
                        val options = voiceOptions.first().overlay
                        overlay.update(attemptId) { it.copy(panels = AssistantOverlayPanels.start(options)) }
                        start(attemptId, prepared.expectedChat, prepared.fromWakeWord)
                    } finally {
                        AssistantCallNotification.hide(context)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                update(attemptId, AssistantVoicePhase.Failed)
            } finally {
                if (activeAttempt.value == attemptId) mutableAttempt.value = null
            }
        }
        callJob?.start()
    }

    internal fun discardPrepared(attemptId: String) {
        if (preparedAttempt?.id != attemptId) return
        preparedAttempt = null
        mutableAttempt.value = null
    }

    internal fun canReopen(attemptId: String): Boolean =
        activeAttempt.value == attemptId && (preparedAttempt?.id == attemptId || callJob?.isActive == true) &&
            canStart() && lockScreen.lockState.value == LockScreenLockState.Unlocked

    internal fun onAssistantRoleLost() {
        activeAttempt.value?.let { hangUp(it) }
    }

    internal fun setCompact(compact: Boolean) {
        mutableCompact.value = compact
    }

    internal fun updatePanels(attempt: String, change: AssistantOverlayPanels.() -> AssistantOverlayPanels) {
        overlay.update(attempt) { it.copy(panels = it.panels?.change()) }
    }

    internal fun setWindowVisible(owner: Any, visible: Boolean) {
        if (visible) windowOwner = owner
        else if (windowOwner === owner) windowOwner = null
        mutableWindowVisible.value = windowOwner != null
    }

    internal suspend fun canShowDot(chat: AssistantChat): Boolean =
        canStart() && resolver.resolve() == AssistantChatState.Ready(chat)

    internal suspend fun loadDotAvatar(chat: AssistantChat): Bitmap? = withTimeoutOrNull(8.seconds) {
        if (!canShowDot(chat)) return@withTimeoutOrNull null
        val client = clients.getOrRestore(chat.sessionId).getOrNull() ?: return@withTimeoutOrNull null
        val peer = client.verifiedAssistantMember(chat.sessionId, chat.roomId)
            ?.takeIf { it.userId.value == chat.confirmedAssistantUserId } ?: return@withTimeoutOrNull null
        val url = peer.avatarUrl?.takeIf { it.startsWith("mxc://") } ?: return@withTimeoutOrNull null
        val bytes = client.matrixMediaLoader.loadMediaThumbnail(MediaSource(url), 128, 128).getOrNull()
            ?.takeIf { it.size <= 512_000 } ?: return@withTimeoutOrNull null
        withContext(Dispatchers.Default) {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
            if (size.outWidth in 1..512 && size.outHeight in 1..512) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
        }
    }

    internal fun toggleMute(attemptId: String) {
        if (activeAttempt.value != attemptId || controllerAttempt != attemptId) return
        val call = controller ?: return
        val snapshot = call.state.value ?: return
        call.setMicrophoneMuted(!snapshot.isMicrophoneMuted)
    }

    internal fun toggleAudioOutput(attemptId: String) {
        if (activeAttempt.value != attemptId || controllerAttempt != attemptId || audioToggleJob?.isActive == true) return
        val attempt = voiceAttempt ?: return
        val output = presentation.value.takeIf { it.attemptId == attemptId }?.voice?.audioOutput ?: return
        audioToggleJob = scope.launch(Dispatchers.Main.immediate) { attempt.toggleAudioOutput(output.peer) }
    }

    internal fun hangUp(attemptId: String, phase: AssistantVoicePhase = AssistantVoicePhase.Ended) {
        if (activeAttempt.value != attemptId) return
        overlay.update(attemptId) {
            it.copy(voice = AssistantVoiceState(phase, assistantName = it.voice.assistantName), captions = emptyList(), spokenCaptionSequence = null)
        }
        mutableAttempt.value = null
        if (preparedAttempt?.id == attemptId) preparedAttempt = null else callJob?.cancel()
    }

    suspend fun chatToOpen(): AssistantChat? {
        val ready = resolver.resolve() as? AssistantChatState.Ready ?: return null
        return ready.chat.takeIf { canStart() }
    }

    internal suspend fun wakeWordTarget(): AssistantChat? {
        if (!isActiveAssistant() || !hasMicrophonePermission() || hasCallInProgress()) return null
        return (resolver.resolve() as? AssistantChatState.Ready)?.chat?.takeIf {
            it.voiceEnabled && (isDeviceUnlocked() || it.wakeWordWhileLocked)
        }
    }

    internal fun hasCallInProgress(): Boolean = activeAttempt.value != null || hasOtherCall()

    private suspend fun start(
        attemptId: String,
        expectedChat: AssistantChat?,
        fromWakeWord: Boolean,
    ) {
        val startedLocked = !isDeviceUnlocked()
        if (!isActiveAssistant() || startedLocked && expectedChat?.wakeWordWhileLocked != true) return update(attemptId, AssistantVoicePhase.Locked)
        val target = when (val selected = resolver.resolve()) {
            AssistantChatState.NotConfigured -> return update(attemptId, AssistantVoicePhase.NotConfigured)
            AssistantChatState.Locked -> return update(attemptId, AssistantVoicePhase.Locked)
            AssistantChatState.Unconfirmed -> return update(attemptId, AssistantVoicePhase.NotConfigured)
            AssistantChatState.Unavailable -> return update(attemptId, AssistantVoicePhase.Failed)
            is AssistantChatState.Ready -> selected.chat
        }
        if ((expectedChat != null && target != expectedChat) || (fromWakeWord && !preferences.getAssistantWakeWordEnabledFlow().first())) {
            return update(attemptId, AssistantVoicePhase.Ended)
        }
        overlay.update(attemptId) {
            it.copy(sessionId = target.sessionId, roomId = target.roomId,
                confirmedAssistantUserId = target.confirmedAssistantUserId, confirmedAssistantDeviceId = target.confirmedAssistantDeviceId)
        }
        if (!target.voiceEnabled) return update(attemptId, AssistantVoicePhase.OpenChat)
        if (!hasMicrophonePermission()) return update(attemptId, AssistantVoicePhase.Permission)
        if (hasOtherCall()) return update(attemptId, AssistantVoicePhase.Busy)

        val peer = withTimeoutOrNull(20.seconds) {
            val client = clients.getOrRestore(target.sessionId).getOrNull() ?: return@withTimeoutOrNull null
            client.verifiedAssistantMember(target.sessionId, target.roomId)
                ?.takeIf { it.userId.value == target.confirmedAssistantUserId }
        } ?: return update(attemptId, AssistantVoicePhase.DirectChatRequired)
        val call = withTimeoutOrNull(15.seconds) { controllers.getOrBuild(target.sessionId) } ?: return update(attemptId, AssistantVoicePhase.Failed)
        val rechecked = resolver.resolve()
        if (rechecked == AssistantChatState.Locked || !isActiveAssistant()) return update(attemptId, AssistantVoicePhase.Locked)
        if (rechecked != AssistantChatState.Ready(target)) return update(attemptId, AssistantVoicePhase.Failed)
        val restricted = startedLocked || !isDeviceUnlocked()
        val lockedPeer = if (restricted) {
            if (!fromWakeWord || expectedChat != target || !target.wakeWordWhileLocked) return update(attemptId, AssistantVoicePhase.Locked)
            withTimeoutOrNull(15.seconds) { nodes.verifiedLockedPeer(target) }
                ?.takeIf { it.peerUserId == peer.userId.value && it.peerDeviceId == target.confirmedAssistantDeviceId }
                ?: return update(attemptId, AssistantVoicePhase.Locked)
        } else {
            null
        }
        if (resolver.resolve() != AssistantChatState.Ready(target) ||
            (fromWakeWord && !preferences.getAssistantWakeWordEnabledFlow().first()) ||
            !isActiveAssistant() || (!restricted && !isDeviceUnlocked())
        ) return update(attemptId, AssistantVoicePhase.Locked)
        if (!hasMicrophonePermission()) return update(attemptId, AssistantVoicePhase.Permission)
        if (hasOtherCall()) return update(attemptId, AssistantVoicePhase.Busy)

        val roomId = RoomId(target.roomId.value)
        // Keep the established muted-until-verified admission for lock-screen calls.
        val audio = createAssistantCallAudio(roomId, allowOpeningCapture = !restricted)
        val callData = audio.callData.withHostReadyTone()
        val viewport = if (restricted) null else avatarViewports.open(CoroutineScope(kotlin.coroutines.coroutineContext), target.sessionId, target.roomId, dot = true)
        val attempt = controllers.beginAssistantVoice(
            sessionId = target.sessionId,
            callData = callData,
            peerId = peer.userId,
            peerDeviceId = target.confirmedAssistantDeviceId,
            requestInputPreview = !restricted,
            requestOpeningAudio = audio.openingCapture != null,
            avatarViewport = viewport != null,
        ) ?: run {
            viewport?.close()
            return update(attemptId, AssistantVoicePhase.Failed)
        }
        avatarViewport = viewport
        voiceAttempt = attempt
        val assistantName = (peer.displayName?.takeIf(String::isNotBlank) ?: peer.userId.extractedDisplayName).takeUnless { restricted }
        overlay.update(attemptId) {
            it.copy(
                voice = it.voice.copy(assistantName = assistantName), sessionId = target.sessionId, roomId = target.roomId,
                confirmedAssistantUserId = target.confirmedAssistantUserId, confirmedAssistantDeviceId = target.confirmedAssistantDeviceId,
            )
        }
        controller = call
        controllerAttempt = attemptId
        avatarSize?.let { viewport?.layout(it.first, it.second) }
        var nodeJob: Job? = null
        var readyToneJob: Job? = null
        var attemptActive = true
        val authorizationJob = scope.launch(Dispatchers.Main.immediate) {
            try {
                assistantChat.first { !target.allowsAssistantConversation(it, restricted) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // An unreadable selection cannot authorize ongoing microphone access.
            }
            try {
                if (activeAttempt.value == attemptId && call.state.value?.callData === callData) call.setMicrophoneMuted(true)
            } finally {
                hangUp(attemptId)
            }
        }
        try {
            if (activeAttempt.value != attemptId) return
            if (!restricted) AssistantCallNotification.show(context, attemptId)
            if (!controllers.start(target.sessionId, call, callData, locked = restricted)) {
                return update(attemptId, AssistantVoicePhase.Busy)
            }
            if (call.state.value?.callData !== callData) return update(attemptId, AssistantVoicePhase.Failed)
            call.setMaximized(false)
            if (!restricted) controllers.setStartingFromAssistant(null)
            if (restricted) {
                // Granting RTC microphone permission starts the call. Confirm the muted snapshot first,
                // then let the SDK join with its local microphone muted.
                call.setMicrophoneMuted(true)
                val muted = withTimeoutOrNull(3.seconds) {
                    call.state.first { snapshot -> snapshot != null && snapshot.callData === callData && snapshot.isMicrophoneMuted }
                }
                if (muted == null || resolver.resolve() != AssistantChatState.Ready(target) || !isActiveAssistant() ||
                    !preferences.getAssistantWakeWordEnabledFlow().first()
                ) return update(attemptId, AssistantVoicePhase.Locked)
            }
            call.setMicrophonePermissionGranted(true)

            val openingResult = MutableStateFlow<AssistantOpeningAudioResult?>(
                AssistantOpeningAudioResult.LiveOnly.takeIf { audio.openingCapture == null },
            )
            val openingAudioJob = audio.openingCapture?.let { capture ->
                scope.launch(Dispatchers.Default) {
                    val result = AssistantOpeningAudioSender.run(attempt, capture)
                    if (result != AssistantOpeningAudioResult.Failed) {
                        openingResult.value = result
                    } else {
                        withContext(Dispatchers.Main.immediate) { hangUp(attemptId, AssistantVoicePhase.Failed) }
                    }
                }
            }
            val captionJob = scope.launch(Dispatchers.Main.immediate) {
                if (!restricted) attempt.transcript.collect { transcript ->
                    if (activeAttempt.value == attemptId) {
                        overlay.update(attemptId) { it.copy(captions = transcript.captions, spokenCaptionSequence = transcript.spokenSequence) }
                    }
                }
            }
            val speechTimeoutJob = scope.launch(Dispatchers.Main.immediate) {
                combine(presentation, voiceOptions) { frame, options ->
                    options.speechTimeoutSeconds.takeIf { frame.attemptId == attemptId && frame.voice.isWaitingForSpeech }
                        ?: 0
                }.distinctUntilChanged().collectLatest { seconds ->
                    if (seconds > 0) {
                        delay(seconds.seconds)
                        val frame = presentation.value
                        if (frame.attemptId == attemptId && frame.voice.isWaitingForSpeech) hangUp(attemptId, AssistantVoicePhase.NoSpeech)
                    }
                }
            }
            val lockscreenGuard = if (restricted) scope.launch(Dispatchers.Main.immediate) {
                while (true) {
                    if (!isActiveAssistant() || resolver.resolve() != AssistantChatState.Ready(target) ||
                        !preferences.getAssistantWakeWordEnabledFlow().first()
                    ) {
                        hangUp(attemptId)
                        break
                    }
                    delay(750)
                }
            } else {
                null
            }
            nodeJob = scope.launch(Dispatchers.Main.immediate) {
                val first = presentation.first {
                    it.attemptId != attemptId || it.voice.phase in readyPhases || it.voice.phase in terminalPhases
                }
                if (activeAttempt.value == attemptId && first.attemptId == attemptId && first.voice.phase in readyPhases) {
                    nodes.runAssistant(
                        target.sessionId.value,
                        target.roomId.value,
                        onReadOnlyLink = { overlay.update(attemptId) { it.copy(toolboxReadOnly = true) } },
                    ) { userId, deviceId ->
                        val lockscreenAllowed = lockedPeer != null && lockedPeer.peerUserId == userId && lockedPeer.peerDeviceId == deviceId
                        attemptActive && activeAttempt.value == attemptId && isActiveAssistant() &&
                            (!restricted || lockscreenAllowed) &&
                            call.state.value?.takeIf { it.callData === callData }
                                ?.isReadyAssistantNodePeer(attempt.presentation.value, userId, deviceId) == true
                    }
                }
            }
            // Diagnostics must never delay, drive or duplicate UI state changes.
            val talkDiagnostics = attempt.presentation.delayedTalkSession().launchIn(scope)
            var speechPrompt = AssistantSpeechPrompt.None
            var microphoneReleased = !restricted
            try {
                combine(
                    call.state,
                    attempt.presentation,
                    audio.openingMicrophoneReady ?: flowOf(false),
                    openingResult,
                ) { snapshot, presentation, localMicrophoneReady, result ->
                    val voice = when {
                        snapshot == null -> AssistantVoiceState(AssistantVoicePhase.Ended)
                        snapshot.callData !== callData -> null
                        snapshot.connection is ElementCallConnection.Ended -> AssistantVoiceState(AssistantVoicePhase.Ended)
                        snapshot.connection is ElementCallConnection.Failed -> AssistantVoiceState(AssistantVoicePhase.Failed)
                        snapshot.connection is ElementCallConnection.RingNotSent -> AssistantVoiceState(AssistantVoicePhase.Failed)
                        lockedPeer != null ->
                            snapshot.toLockscreenVoiceState(presentation, lockedPeer.peerUserId, lockedPeer.peerDeviceId, microphoneReleased)
                        else -> snapshot.toVoiceState(presentation.readyPeers, presentation.talkStates, presentation.audioOutputs)
                    }
                    voice?.copy(
                        localOpeningMicrophoneReady = localMicrophoneReady && result == null && !voice.muted && voice.phase.isOngoing,
                        openingAudioPending = result == null,
                    ) to result
                }.first { (voice, result) ->
                    if (activeAttempt.value != attemptId) return@first true
                    if (voice == null) return@first false
                    if (!microphoneReleased && voice.phase in readyPhases) {
                        microphoneReleased = true
                        call.setMicrophoneMuted(false)
                    }
                    val nextPrompt = speechPrompt.next(voice, result)
                    overlay.update(attemptId) { frame ->
                        frame.copy(voice = voice.copy(assistantName = assistantName, repeatOpeningSpeech = nextPrompt == AssistantSpeechPrompt.Repeat))
                    }
                    if (speechPrompt == AssistantSpeechPrompt.None && nextPrompt != AssistantSpeechPrompt.None) {
                        readyToneJob = playReadyTone(attemptId)
                    }
                    speechPrompt = nextPrompt
                    val ended = voice.phase in terminalPhases
                    if (ended && activeAttempt.value == attemptId) mutableAttempt.value = null
                    ended
                }
            } finally {
                openingAudioJob?.cancel()
                talkDiagnostics.cancel()
                captionJob.cancel()
                speechTimeoutJob.cancel()
                lockscreenGuard?.cancel()
            }
        } finally {
            viewport?.close()
            avatarViewport = null
            attemptActive = false
            authorizationJob.cancel()
            nodeJob?.cancel()
            audioToggleJob?.cancel()
            voiceAttempt = null
            attempt.close()
            overlay.update(attemptId) { it.copy(captions = emptyList(), spokenCaptionSequence = null) }
            withContext(NonCancellable) {
                readyToneJob?.cancelAndJoin()
                val snapshot = call.state.value
                if (snapshot == null || snapshot.callData === callData) {
                    if (snapshot != null) {
                        call.setMaximized(false)
                        if (restricted) call.setMicrophoneMuted(true)
                        call.hangUp()
                    }
                    withTimeoutOrNull(4.seconds) {
                        call.state.first { it?.callData !== callData }
                    }
                }
            }
            controller = null
            controllerAttempt = null
        }
    }

    private fun update(attemptId: String, phase: AssistantVoicePhase) {
        if (activeAttempt.value != attemptId) return
        overlay.update(attemptId) { it.copy(voice = AssistantVoiceState(phase)) }
        mutableAttempt.value = null
    }

    private fun canStart(): Boolean = isDeviceUnlocked() && isActiveAssistant()

    internal fun isDeviceUnlocked(): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return false
        return !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
    }

    internal fun isActiveAssistant(): Boolean =
        VoiceInteractionService.isActiveService(context, ComponentName(context, AssistantVoiceService::class.java))

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun hasOtherCall(): Boolean =
        currentCall.currentCall.value != CurrentCall.None || controllers.withRunningCall() != null

    private fun playReadyTone(attemptId: String): Job =
        scope.launch {
            if (activeAttempt.value != attemptId) return@launch
            val tone = runCatching { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 65) }.getOrNull() ?: return@launch
            try {
                tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                delay(180)
            } finally {
                tone.release()
            }
        }
}

internal fun AssistantChat.allowsAssistantConversation(selection: AssistantChat?, restricted: Boolean): Boolean =
    selection != null && selection.voiceEnabled && hasSameConfirmedAssistantAs(selection) && (!restricted || selection.wakeWordWhileLocked)

private val readyPhases = setOf(AssistantVoicePhase.Connected, AssistantVoicePhase.Muted)
private val terminalPhases = setOf(AssistantVoicePhase.Ended, AssistantVoicePhase.NoSpeech, AssistantVoicePhase.Failed)

private fun AssistantVoicePresentation.waitingTalkSession(): String? =
    talkStates.values.singleOrNull()?.takeIf { it.activity == null }?.sessionId

/** An audio link and a confirmed speech status are distinct. Never synthesize readiness. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<AssistantVoicePresentation>.delayedTalkSession(): Flow<String?> =
    map { it.waitingTalkSession() }.distinctUntilChanged().transformLatest { waiting ->
        emit(null)
        if (waiting != null) {
            delay(5_000)
            Timber.tag("AssistantTalk").w("No activity snapshot five seconds after the Talk offer")
            emit(waiting)
        }
    }

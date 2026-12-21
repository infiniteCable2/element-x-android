/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.callnative.impl

import android.content.Context
import androidx.compose.runtime.Composable
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import io.element.android.call.api.ElementCallController
import io.element.android.call.api.ElementCallData
import io.element.android.call.api.ElementCallNotificationConfig
import io.element.android.call.api.ElementCallOptions
import io.element.android.call.api.ElementCallRoomContext
import io.element.android.call.api.ElementCallRoomContextProvider
import io.element.android.call.api.audio.CallAudioDeviceController
import io.element.android.call.api.rtc.MatrixRtcConnectionState
import io.element.android.call.api.rtc.MatrixRtcLogLevel
import io.element.android.call.api.rtc.MatrixRtcLoggingConfiguration
import io.element.android.call.api.rtc.MatrixRtcTileKind
import io.element.android.call.impl.ElementCallStack
import io.element.android.call.impl.audio.DefaultCallAudioDeviceController
import io.element.android.call.ui.ElementCallActivity
import io.element.android.features.call.api.CallAudioHandoff
import io.element.android.features.call.api.CallAvatarViewport
import io.element.android.features.call.api.CallAvatarViewports
import io.element.android.features.call.api.CallData
import io.element.android.features.call.api.CurrentCallTracker
import io.element.android.features.call.api.RingingCallTracker
import io.element.android.features.callnative.api.MatrixRtcBackendFactory
import io.element.android.features.callnative.impl.analytics.ElementXCallAnalytics
import io.element.android.libraries.di.annotations.AppCoroutineScope
import io.element.android.libraries.di.annotations.ApplicationContext
import io.element.android.libraries.featureflag.api.FeatureFlagService
import io.element.android.libraries.featureflag.api.FeatureFlags
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.tracing.LogLevel
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.push.api.notifications.ForegroundServiceType
import io.element.android.libraries.push.api.notifications.NotificationIdProvider
import io.element.android.services.appnavstate.api.AppForegroundStateService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.matrix.rtc.FfiToDeviceRecipient
import org.matrix.rtc.MatrixBackend
import timber.log.Timber
import io.element.android.call.api.rtc.id.RoomId as CallRoomId

/**
 * The native call controller of a session, built on demand.
 *
 * An interface so that what starts calls can be tested without the real stack, which loads the RTC
 * native library.
 */
interface ElementCallControllers {
    /**
     * The session's controller, building its call stack on first use. Null when there is no such
     * session - logged out, or a session id that cannot be restored.
     */
    suspend fun getOrBuild(sessionId: SessionId): ElementCallController?

    suspend fun start(
        session: SessionId,
        controller: ElementCallController,
        data: ElementCallData,
        regular: CallData? = null,
        locked: Boolean = false,
    ): Boolean

    @Composable
    fun ObserveTiles(content: @Composable () -> Unit) = content()

    /**
     * The session's controller once its stack exists, and null until then. Never builds one.
     *
     * A flow rather than a getter because the stack appears part-way through the session's life, when
     * a call is first placed or answered, and whatever draws the call has to notice when it does.
     */
    fun controller(sessionId: SessionId): Flow<ElementCallController?>

    /** Defer the in-app call screen until the system assistant has minimised its new call. */
    fun setStartingFromAssistant(sessionId: SessionId?)

    /** Redact the native call notification and suppress the full call screen for a lock-screen assistant call. */
    fun setLockscreenAssistantCall(sessionId: SessionId?)

    /** Scope the native RTC presentation and audio preference to this Assistant Voice call. */
    fun beginAssistantVoice(
        sessionId: SessionId,
        callData: ElementCallData,
        peerId: UserId,
        peerDeviceId: String? = null,
        requestInputPreview: Boolean = false,
        requestOpeningAudio: Boolean = false,
        avatarViewport: Boolean = false,
    ): AssistantVoiceAttempt?

    /**
     * The controller of whichever session currently has a call, or null when none does.
     *
     * For the Activity-level seams, which are app-scoped and have no session of their own to ask. Only
     * sessions whose stack is already built are considered, so asking cannot start one.
     */
    fun withRunningCall(): ElementCallController?
}

/**
 * Builds one call stack per session, from a Matrix client, and keeps it for the session's life.
 *
 * App-scoped and keyed by session id rather than session-scoped, because everything that starts a call
 * is app-scoped: the push path that resolves a ringing call, the notification it posts, and the Activity
 * that answers it all run on a [MatrixClient] fetched by id, and none of them has a session graph. A
 * session-scoped stack could only be reached after the user had navigated into the session, so answering
 * a call notification after a cold start would find nothing to answer with.
 *
 * One stack serves every call in a session; each call opens and closes its own room underneath, which
 * the component does itself.
 */
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class DefaultElementCallControllers(
    @ApplicationContext private val context: Context,
    private val matrixClientProvider: MatrixClientProvider,
    private val backendFactory: MatrixRtcBackendFactory,
    private val currentCallTracker: CurrentCallTracker,
    private val ringingCallTracker: RingingCallTracker,
    private val appForegroundStateService: AppForegroundStateService,
    private val appPreferencesStore: AppPreferencesStore,
    private val featureFlagService: FeatureFlagService,
    private val analytics: ElementXCallAnalytics,
    private val handoff: CallAudioHandoff,
    private val integration: NativeCallMedia,
    private val viewports: CallAvatarViewports,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ElementCallControllers {
    // A flow rather than a plain map because what draws the call has to see the stack appear.
    private val stacks = MutableStateFlow<Map<SessionId, SessionCallStack>>(emptyMap())
    private val startingFromAssistant = MutableStateFlow<SessionId?>(null)

    // One at a time across every session: two calls placed at once must not race into two stacks for
    // the same session, because only one of them would ever be closed.
    private val mutex = Mutex()

    private val regularVideo = MutableStateFlow<NativeVideoViewport?>(null)
    private val releasing = MutableStateFlow<CompletableDeferred<Unit>?>(null)

    @Composable
    override fun ObserveTiles(content: @Composable () -> Unit) {
        integration.ObserveTiles({ id, w, h -> regularVideo.value?.layout(id, w, h) }, content)
    }

    override suspend fun start(
        session: SessionId,
        controller: ElementCallController,
        data: ElementCallData,
        regular: CallData?,
        locked: Boolean,
    ): Boolean {
        val stack = stacks.value[session]?.takeIf { it.stack.controller === controller } ?: return false
        if (withRunningCall() != null) return false
        // State can be empty while AudioRecord and the previous route are still being released.
        val previous = releasing.value
        if (previous != null && withTimeoutOrNull(4_000) { previous.await() } == null) return false
        val lease = handoff.acquire() ?: return false
        val released = CompletableDeferred<Unit>()
        var transferred = false
        var video: NativeVideoViewport? = null

        fun release() {
            regularVideo.compareAndSet(video, null)
            stack.stateEvents.videoCall = null
            if (locked) setLockscreenAssistantCall(null)
            if (regular == null) setStartingFromAssistant(null)
            try {
                video?.close()
            } finally {
                lease.close()
                releasing.compareAndSet(released, null)
                released.complete(Unit)
            }
        }

        try {
            if (regular != null && data.isDm && !regular.isAudioCall && integration.reportsTiles) {
                val viewport = viewports.open(appScope, session, regular.roomId, dot = false)
                if (viewport != null) {
                    video = NativeVideoViewport(controller, viewport)
                    stack.stateEvents.videoCall = data
                    regularVideo.value = video
                }
            }
            if (stacks.value[session] !== stack || withRunningCall() != null) return false
            if (regular != null && !ringingCallTracker.isCurrentInvitation(regular)) return false
            if (regular == null) setStartingFromAssistant(session)
            if (locked) setLockscreenAssistantCall(session)
            currentCoroutineContext().ensureActive()
            // Once admitted, the controller owns the recorder even if the initiating UI disappears.
            withContext(NonCancellable) {
                if (integration.start(controller, data)) {
                    transferred = true
                    releasing.value = released
                    appScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        val monitor = video?.let { launch { it.follow() } }
                        try {
                            combine(controller.state, stacks) { state, current -> state == null || current[session] !== stack }.first { it }
                        } finally {
                            monitor?.cancel()
                            try {
                                withContext(NonCancellable) { integration.awaitRelease(controller) }
                            } finally {
                                release()
                            }
                        }
                    }
                }
            }
            return transferred
        } finally {
            if (!transferred) release()
        }
    }

    override suspend fun getOrBuild(sessionId: SessionId): ElementCallController? = mutex.withLock {
        stacks.value[sessionId]?.let { return@withLock it.stack.controller }
        val client = matrixClientProvider.getOrRestore(sessionId).getOrNull()
        if (client == null) {
            Timber.w("NativeCall: no client for $sessionId, cannot start a call")
            return@withLock null
        }
        val stateEvents = AssistantRtcStateEvents(
            userId = client.sessionId.value,
            activeCallData = { stacks.value[sessionId]?.stack?.controller?.state?.value?.callData },
        )
        val backend = backendFactory.create(client, stateEvents)
        build(client, backend, stateEvents).also { stack ->
            val sessionStack = SessionCallStack(stack, stateEvents, backend)
            stacks.update { it + (sessionId to sessionStack) }
            client.sessionCoroutineScope.launch { stack.controller.followConnectivity(client.syncService.isOnline) }
            // The client's scope is the stack's lifetime: the component has no shutdown of its own, so
            // cancelling this at logout is what stops the RTC core. Closing here only releases the
            // component's own reference, so a dead stack is not left behind it.
            client.sessionCoroutineScope.coroutineContext.job.invokeOnCompletion {
                stacks.update { map -> if (map[sessionId] === sessionStack) map - sessionId else map }
                stack.close()
            }
        }.controller
    }

    override fun controller(sessionId: SessionId): Flow<ElementCallController?> =
        combine(stacks, startingFromAssistant) { stacks, assistantSession ->
            stacks[sessionId]?.stack?.controller?.takeUnless { sessionId == assistantSession }
        }.distinctUntilChanged()

    override fun setStartingFromAssistant(sessionId: SessionId?) {
        startingFromAssistant.value = sessionId
    }

    private val lockscreenAssistantSession = MutableStateFlow<SessionId?>(null)

    override fun setLockscreenAssistantCall(sessionId: SessionId?) {
        lockscreenAssistantSession.value = sessionId
    }

    override fun beginAssistantVoice(
        sessionId: SessionId,
        callData: ElementCallData,
        peerId: UserId,
        peerDeviceId: String?,
        requestInputPreview: Boolean,
        requestOpeningAudio: Boolean,
        avatarViewport: Boolean,
    ): AssistantVoiceAttempt? {
        val session = stacks.value[sessionId] ?: return null
        return session.stateEvents.begin(
            roomId = callData.roomId.value,
            peerId = peerId.value,
            peerDeviceId = peerDeviceId,
            requestInputPreview = requestInputPreview,
            requestOpeningAudio = requestOpeningAudio,
            avatarViewport = avatarViewport,
            callData = callData,
        ) { peer, content ->
            val delivery = session.backend.sendToDeviceMessage(
                listOf(FfiToDeviceRecipient(peer.userId, peer.deviceId)),
                ASSISTANT_MEDIA_EVENT_TYPE,
                content,
            ).singleOrNull()
            delivery != null && delivery.error == null
        }
    }

    override fun withRunningCall(): ElementCallController? =
        stacks.value.values.firstNotNullOfOrNull { sessionStack ->
            sessionStack.stack.controller.takeIf { it.state.value != null }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun build(client: MatrixClient, backend: MatrixBackend, stateEvents: AssistantRtcStateEvents): ElementCallStack {
        analytics.awaitConsent()
        val provider = ElementXRoomContextProvider(client)
        val defaultAudio = DefaultCallAudioDeviceController(context)
        return ElementCallStack.Builder(context, backend)
            .audioDeviceController(object : CallAudioDeviceController by defaultAudio {
                override fun start(preferLoudspeaker: Boolean) {
                    val callData = stacks.value[client.sessionId]?.stack?.controller?.state?.value?.callData
                    defaultAudio.start(preferLoudspeaker || stateEvents.ownsCall(callData))
                }
            })
            .lifecycleListener(
                ElementXCallLifecycleListener(
                    sessionId = client.sessionId,
                    currentCallTracker = currentCallTracker,
                    ringingCallTracker = ringingCallTracker,
                    sessionCoroutineScope = client.sessionCoroutineScope,
                    appForegroundStateService = appForegroundStateService,
                )
            )
            .roomContext(object : ElementCallRoomContextProvider {
                override fun roomContext(roomId: CallRoomId): Flow<ElementCallRoomContext> =
                    lockscreenAssistantSession.map { it == client.sessionId }.distinctUntilChanged().flatMapLatest { restricted ->
                        if (restricted) {
                            flowOf(ElementCallRoomContext(context.applicationInfo.loadLabel(context.packageManager).toString(), false, emptyMap()))
                        } else {
                            provider.roomContext(roomId)
                        }
                    }
            })
            .options(options(client.sessionId))
            .analytics(analytics)
            .build(scope = client.sessionCoroutineScope)
    }

    private suspend fun options(sessionId: SessionId) = ElementCallOptions(
        logging = loggingConfiguration(),
        // Shows the call's developer options (tile stats) in its Preferences sheet.
        isDeveloperModeEnabled = appPreferencesStore.isDeveloperModeEnabledFlow().first(),
        notification = ElementCallNotificationConfig(
            // The same id the WebView call's foreground service uses, so that the two paths cannot
            // leave two ongoing-call notifications in the shade.
            notificationId = NotificationIdProvider.getForegroundServiceNotificationId(ForegroundServiceType.ONGOING_CALL),
            // The call screen itself, which shows over the lock screen, rather than the launcher Activity.
            contentIntent = { service ->
                if (lockscreenAssistantSession.value == sessionId) null else ElementCallActivity.pendingIntent(service)
            },
        ),
    )

    /**
     * Read here rather than in `PlatformInitializer`, where the Rust SDK's tracing is configured: the
     * core applies this when it first loads, which is when a call is first placed, and this is the first
     * place where both the preference and the flag are readable.
     */
    private suspend fun loggingConfiguration(): MatrixRtcLoggingConfiguration {
        val logLevel = appPreferencesStore.getTracingLogLevelFlow().first()
        return MatrixRtcLoggingConfiguration(
            // Floored at debug: turning the SDK level down to quiet the timeline and event-cache
            // traces is exactly what you do while working on calls, and it must not also silence the
            // RTC core. The core's own filter holds down the parts that log per frame.
            logLevel = maxOf(logLevel, LogLevel.DEBUG).toMatrixRtcLogLevel(),
            writesToLogcat = featureFlagService.isFeatureEnabled(FeatureFlags.PrintLogsToLogcat),
        )
    }

    private fun LogLevel.toMatrixRtcLogLevel(): MatrixRtcLogLevel = when (this) {
        LogLevel.ERROR -> MatrixRtcLogLevel.ERROR
        LogLevel.WARN -> MatrixRtcLogLevel.WARN
        LogLevel.INFO -> MatrixRtcLogLevel.INFO
        LogLevel.DEBUG -> MatrixRtcLogLevel.DEBUG
        LogLevel.TRACE -> MatrixRtcLogLevel.TRACE
    }

    private data class SessionCallStack(val stack: ElementCallStack, val stateEvents: AssistantRtcStateEvents, val backend: MatrixBackend)
}

/** The app selects the appropriate SDK at build time. */
interface NativeCallMedia {
    val reportsTiles: Boolean
    suspend fun start(controller: ElementCallController, data: ElementCallData): Boolean
    suspend fun awaitRelease(controller: ElementCallController)

    @Composable
    fun ObserveTiles(onLayout: (String, Int, Int) -> Unit, content: @Composable () -> Unit)
}

internal class NativeVideoViewport(
    private val controller: ElementCallController,
    private val viewport: CallAvatarViewport,
) : AutoCloseable {
    private val slots = MutableStateFlow<Map<String, Pair<Int, Int>>>(emptyMap())

    fun layout(id: String, width: Int, height: Int) {
        slots.update { if (width > 0 && height > 0) it + (id to (width to height)) else it - id }
    }

    suspend fun follow() {
        var visible = false
        combine(controller.state, slots) { state, sizes ->
            state?.takeIf { it.isCameraEnabled && it.isCameraPermissionGranted }?.roster?.ranked?.firstOrNull {
                it.id.kind == MatrixRtcTileKind.PERSON && it.id != state.ownTile?.id &&
                    it.connection == MatrixRtcConnectionState.CONNECTED && it.deviceId != null && it.unableToDecrypt == null &&
                    it.userId.value + ":" + it.deviceId + ":0" == viewport.tileId
            }?.let { sizes[it.id.memberId] }
        }.distinctUntilChanged().collectLatest { bounds ->
            if (bounds != null) {
                visible = true
                viewport.layout(bounds.first, bounds.second)
            } else if (visible) {
                // A re-layout or a PiP transition can briefly unmount both slots.
                delay(300)
                viewport.hide()
                visible = false
            }
        }
    }

    override fun close() = viewport.close()
}

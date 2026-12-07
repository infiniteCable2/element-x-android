/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.appnav.session.ToolboxSyncRequest
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolSession
import io.element.android.features.androidtoolbox.api.AndroidToolbox
import io.element.android.features.androidtoolbox.api.AssistantNodePairing
import io.element.android.features.androidtoolbox.api.MatrixNodeCarrier
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentityStore
import io.element.android.features.androidtoolbox.api.OpenClawInvokeDeadline
import io.element.android.features.androidtoolbox.api.OpenClawNodeBinding
import io.element.android.features.androidtoolbox.api.OpenClawNodeBindingStore
import io.element.android.features.androidtoolbox.api.OpenClawNodeConnection
import io.element.android.features.androidtoolbox.api.OpenClawNodeSetup
import io.element.android.features.androidtoolbox.api.OpenClawNodeTools
import io.element.android.features.androidtoolbox.impl.AndroidToolTargets
import io.element.android.features.androidtoolbox.impl.ApprovedWifiAccess
import io.element.android.features.androidtoolbox.impl.StandaloneAndroidToolLauncher
import io.element.android.features.networkmonitor.api.NetworkMonitor
import io.element.android.features.networkmonitor.api.NetworkStatus
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannelFactory
import io.element.android.libraries.matrix.api.device.MatrixDevicePeer
import io.element.android.libraries.matrix.api.encryption.identity.IdentityState
import io.element.android.libraries.matrix.api.exception.isNetworkError
import io.element.android.libraries.matrix.api.sync.SyncState
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.x.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import timber.log.Timber
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/** One exact verified Matrix peer plus one native node grant. Pairing never grants foreground app-control rights. */
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
@Inject
class AssistantNodeCoordinator(
    private val peers: AssistantNodePeerResolver,
    private val clients: MatrixClientProvider,
    private val channels: EncryptedDeviceChannelFactory,
    private val identities: OpenClawDeviceIdentityStore,
    private val credentials: OpenClawDeviceAuthStore,
    private val bindings: OpenClawNodeBindingStore,
    private val toolbox: AndroidToolbox,
    private val toolTargets: AndroidToolTargets,
    private val surface: AssistantToolSurface,
    private val clock: AssistantNodeClock,
    private val wifi: ApprovedWifiAccess,
    private val toolboxSyncRequest: ToolboxSyncRequest,
    private val networkMonitor: NetworkMonitor,
) : AssistantNodePairing {
    private val active = Mutex()
    private val standaloneOwner = Mutex()
    private val pairingRevision = MutableStateFlow(0L)
    private val liveStatus = MutableStateFlow<LiveStatus?>(null)
    private val standaloneTarget = MutableStateFlow<Pair<String, String>?>(null)
    private val admission = Any()
    private val callRequests = MutableStateFlow(0)
    private var standaloneRequest: StandaloneRequest? = null
    // Kept under standaloneOwner across connection lifetimes and replaced when the pinned binding changes.
    private var standaloneCloses: StandaloneCloses? = null
    // Ending a standalone link does not turn off the gateway's cross-channel setting.
    private var foregroundScopeBinding: OpenClawNodeBinding? = null

    private class StandaloneCloses(val binding: OpenClawNodeBinding) {
        val pending = ArrayDeque<String>()
    }

    private class StandaloneRequest(val binding: OpenClawNodeBinding, val pendingCloses: ArrayDeque<String>) {
        var link: Job? = null
        var pausedLink: Job? = null
        var callScopeConfirmed: Boolean? = null
        var profileActions = false
        var foregroundCall: (() -> Boolean)? = null
    }

    private class ForegroundScopeUnconfirmed : IllegalStateException()
    private class ProfileActionsSupported : IllegalStateException()
    private class TransportInterrupted(cause: Throwable? = null) : IOException(cause)
    private enum class SessionEnd { Terminal, TransportInterrupted, LinkRenewal, UpgradeToProfileActions }

    internal fun observeStandalone(chat: AssistantChat) = observeStandalone(chat.sessionId, chat.roomId)

    internal fun observeStandalone(sessionId: SessionId, roomId: RoomId) = standaloneTarget.map {
        it == (sessionId.value to roomId.value)
    }

    internal fun observeStatus(chat: AssistantChat) = observeStatus(chat.sessionId, chat.roomId)

    internal fun observeSavedBinding(sessionId: SessionId, roomId: RoomId) = pairingRevision.map {
        bindings.load().getOrNull()?.takeIf { it.sessionId == sessionId.value && it.roomId == roomId.value }
    }

    internal fun observeStatus(sessionId: SessionId, roomId: RoomId) = combine(
        pairingRevision.map { bindings.load() },
        liveStatus,
    ) { saved, live ->
        val binding = saved.getOrNull()?.takeIf { it.sessionId == sessionId.value && it.roomId == roomId.value }
        when {
            saved.isFailure -> AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Unavailable)
            binding == null -> AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Missing)
            else -> live?.takeIf { it.binding == binding }?.status ?: AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved)
        }
    }

    private data class LiveStatus(val binding: OpenClawNodeBinding, val status: AssistantToolboxStatus)

    override suspend fun pair(sessionId: String, roomId: String, peerDeviceId: String, setupCode: String): AssistantNodePairing.Outcome {
        val setup = OpenClawNodeSetup.parse(setupCode).getOrNull() ?: return AssistantNodePairing.Outcome.InvalidSetup
        if (!active.tryLock()) return AssistantNodePairing.Outcome.Failed
        try {
            val selected = peers.resolve(sessionId, roomId, peerDeviceId.trim()) ?: return AssistantNodePairing.Outcome.UnverifiedChat
            runLink(selected.second, setup, surface.launcher, pairingOnly = true, isInvocationCurrent = { true })
            return AssistantNodePairing.Outcome.Paired
        } catch (_: TimeoutCancellationException) {
            return AssistantNodePairing.Outcome.Failed
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return AssistantNodePairing.Outcome.Failed
        } finally {
            active.unlock()
        }
    }

    /** Owned by one assistant call attempt, cancelled when that attempt ends. Hiding its window revokes app-launch rights. */
    internal suspend fun verifiedLockedPeer(target: AssistantChat): OpenClawNodeBinding? {
        val saved = bindings.load().getOrNull() ?: return null
        if (saved.sessionId != target.sessionId.value || saved.roomId != target.roomId.value) return null
        return saved.takeIf { peers.resolve(saved.sessionId, saved.roomId, saved.peerDeviceId)?.second == saved }
    }

    suspend fun runAssistant(
        sessionId: String,
        roomId: String,
        lockscreenNavigationOnly: Boolean = false,
        onReadOnlyLink: () -> Unit = {},
        isInvocationCurrent: (String, String) -> Boolean,
    ) {
        var readLink: Job? = null
        var previousBinding: OpenClawNodeBinding? = null
        var requireCallScope = false
        var pendingCloses: ArrayDeque<String>? = null
        var sharedCall: (() -> Boolean)? = null
        val admitted = synchronized(admission) {
            val reader = standaloneRequest
            if (reader != null && reader.binding.sessionId == sessionId && reader.profileActions && !lockscreenNavigationOnly) {
                // The Node and voice rooms may be chosen separately. The running voice session must
                // independently prove the exact same decryption-ready Matrix device as the profile link.
                val binding = reader.binding
                val current = { isInvocationCurrent(binding.peerUserId, binding.peerDeviceId) }
                if (reader.foregroundCall != null || !current()) {
                    false
                } else {
                    reader.foregroundCall = current
                    sharedCall = current
                    true
                }
            } else if (reader?.link != null &&
                (reader.callScopeConfirmed == false || reader.binding.sessionId != sessionId || reader.binding.roomId != roomId)
            ) {
                false
            } else {
                callRequests.value++
                requireCallScope = foregroundScopeBinding?.let { it.sessionId == sessionId && it.roomId == roomId } == true
                if (reader != null && reader.binding.sessionId == sessionId && reader.binding.roomId == roomId) {
                    readLink = reader.link
                    previousBinding = reader.binding
                    reader.pausedLink = readLink
                    pendingCloses = reader.pendingCloses
                }
                true
            }
        }
        if (!admitted) {
            onReadOnlyLink()
            return
        }
        sharedCall?.let { current ->
            try {
                awaitCancellation()
            } finally {
                synchronized(admission) {
                    standaloneRequest?.takeIf { it.foregroundCall === current }?.foregroundCall = null
                }
            }
        }
        try {
            readLink?.cancel()
            runSession(
                sessionId,
                roomId,
                lockscreenNavigationOnly = lockscreenNavigationOnly,
                expectedBinding = previousBinding,
                requireCallScope = requireCallScope,
                pendingCloses = pendingCloses,
                onCallScopeUnavailable = onReadOnlyLink,
                isInvocationCurrent = isInvocationCurrent,
            )
        } finally {
            synchronized(admission) { callRequests.value-- }
        }
    }

    internal suspend fun runStandalone(
        binding: OpenClawNodeBinding,
        availability: () -> AssistantNodeLifecycle.Availability? = { null },
    ) = standaloneOwner.withLock {
        runStandaloneLink(binding, availability)
    }

    private suspend fun runStandaloneLink(
        saved: OpenClawNodeBinding,
        availability: () -> AssistantNodeLifecycle.Availability?,
    ) = coroutineScope {
        val owner = currentCoroutineContext().job
        if (bindings.load().getOrNull() != saved) return@coroutineScope
        val sessionId = saved.sessionId
        val roomId = saved.roomId
        val closes = standaloneCloses?.takeIf { it.binding == saved } ?: StandaloneCloses(saved).also { standaloneCloses = it }
        val request = StandaloneRequest(saved, closes.pending)
        synchronized(admission) {
            standaloneRequest = request
            standaloneTarget.value = sessionId to roomId
            foregroundScopeBinding = saved
        }
        try {
            val networkAvailable = combine(networkMonitor.connectivity, networkMonitor.isNetworkBlocked) { connectivity, blocked ->
                connectivity == NetworkStatus.Connected && !blocked
            }
            var retryIndex = 0
            while (owner.isActive) {
                callRequests.first { it == 0 }
                networkAvailable.first { it }
                var end: SessionEnd? = null
                var connectedAtMs: Long? = null
                val link = launch(start = CoroutineStart.LAZY) {
                    end = runSession(
                        sessionId,
                        roomId,
                        standalone = true,
                        profileActions = request.profileActions,
                        availability = availability,
                        expectedBinding = saved,
                        recoveringTransport = retryIndex > 0,
                        pendingCloses = request.pendingCloses,
                        onConnected = { if (connectedAtMs == null) connectedAtMs = clock.elapsedRealtimeMs() },
                        onCallScope = { confirmed ->
                            synchronized(admission) { request.callScopeConfirmed = confirmed }
                        },
                    ) { _, _ -> owner.isActive }
                }
                val admitted = synchronized(admission) {
                    if (callRequests.value != 0) false else {
                        request.callScopeConfirmed = null
                        request.link = link
                        true
                    }
                }
                if (!admitted) {
                    link.cancel()
                    continue
                }
                link.start()
                link.join()
                val pausedByCall = synchronized(admission) {
                    request.link = null
                    (request.pausedLink === link).also { request.pausedLink = null }
                }
                when (end) {
                    SessionEnd.Terminal -> break
                    SessionEnd.LinkRenewal -> retryIndex = 0
                    SessionEnd.UpgradeToProfileActions -> synchronized(admission) {
                        request.profileActions = true
                        retryIndex = 0
                    }
                    SessionEnd.TransportInterrupted -> {
                        if (connectedAtMs?.let { clock.elapsedRealtimeMs() - it >= STABLE_LINK.inWholeMilliseconds } == true) retryIndex = 0
                        val backoff = TRANSPORT_RETRY_DELAYS[retryIndex]
                        retryIndex = (retryIndex + 1).coerceAtMost(TRANSPORT_RETRY_DELAYS.lastIndex)
                        delay(backoff)
                    }
                    null -> if (!pausedByCall) break
                }
            }
        } finally {
            synchronized(admission) {
                standaloneRequest = null
                standaloneTarget.value = null
                toolboxSyncRequest.update(null)
            }
        }
    }

    private suspend fun runSession(
        sessionId: String,
        roomId: String,
        lockscreenNavigationOnly: Boolean = false,
        standalone: Boolean = false,
        profileActions: Boolean = false,
        availability: () -> AssistantNodeLifecycle.Availability? = { null },
        expectedBinding: OpenClawNodeBinding? = null,
        requireCallScope: Boolean = false,
        recoveringTransport: Boolean = false,
        pendingCloses: ArrayDeque<String>? = null,
        onConnected: () -> Unit = {},
        onCallScope: (Boolean) -> Unit = {},
        onCallScopeUnavailable: () -> Unit = {},
        isInvocationCurrent: (String, String) -> Boolean,
    ): SessionEnd {
        // A quick redial can be ready while the previous Node sends its bounded close.
        active.lock()
        var binding: OpenClawNodeBinding? = null
        var wifiObservation: AutoCloseable? = null
        fun useWifiObservation(required: Boolean) {
            if (required && wifiObservation == null) {
                wifiObservation = wifi.observe()
            } else if (!required) {
                wifiObservation?.close()
                wifiObservation = null
            }
        }
        try {
            val selected = bindings.load().getOrThrow()?.takeIf {
                it.sessionId == sessionId && it.roomId == roomId && (expectedBinding == null || expectedBinding == it)
            } ?: return SessionEnd.Terminal
            binding = selected
            if (!isInvocationCurrent(selected.peerUserId, selected.peerDeviceId)) return SessionEnd.Terminal
            val previousFailure = liveStatus.value?.takeIf { it.binding == selected }?.status?.lastFailure
            setStatus(selected, AssistantToolboxStatus.Connection.Connecting, previousFailure)
            while (isInvocationCurrent(selected.peerUserId, selected.peerDeviceId)) {
                try {
                    runLink(
                        selected,
                        null,
                        surface.launcher,
                        pairingOnly = false,
                        lockscreenNavigationOnly = lockscreenNavigationOnly,
                        standalone = standalone,
                        profileActions = profileActions,
                        availability = availability,
                        requireCallScope = requireCallScope,
                        recoveringTransport = recoveringTransport,
                        pendingCloses = pendingCloses,
                        useWifiObservation = ::useWifiObservation,
                        onReady = onCallScope,
                        onConnectionStatus = {
                            setStatus(selected, it)
                            if (it == AssistantToolboxStatus.Connection.Connected) onConnected()
                        },
                    ) {
                        isInvocationCurrent(selected.peerUserId, selected.peerDeviceId)
                    }
                    if (standalone) return SessionEnd.LinkRenewal
                    break
                } catch (_: OpenClawNodeConnection.NetworkToolRequiresReconnect) {
                    setStatus(selected, AssistantToolboxStatus.Connection.Connecting)
                }
            }
        } catch (_: ProfileActionsSupported) {
            return SessionEnd.UpgradeToProfileActions
        } catch (_: TimeoutCancellationException) {
            binding?.takeIf { isInvocationCurrent(it.peerUserId, it.peerDeviceId) }?.let {
                setStatus(it, AssistantToolboxStatus.Connection.Idle, AssistantToolboxStatus.Failure.TimedOut)
            }
            if (standalone) return SessionEnd.TransportInterrupted
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (error is ForegroundScopeUnconfirmed) onCallScopeUnavailable()
            val acknowledgementTimedOut = error is OpenClawNodeConnection.CatalogUpdateTimedOut || error is OpenClawNodeConnection.ReadLinkDrainTimedOut
            // Toolbox failure does not end a healthy voice call or invent a Talk status.
            binding?.takeIf { isInvocationCurrent(it.peerUserId, it.peerDeviceId) }?.let {
                val failure = when {
                    error is OpenClawNodeConnection.ConnectionRejected -> AssistantToolboxStatus.Failure.Rejected
                    acknowledgementTimedOut -> AssistantToolboxStatus.Failure.TimedOut
                    else -> AssistantToolboxStatus.Failure.Unavailable
                }
                setStatus(it, AssistantToolboxStatus.Connection.Idle, failure)
            }
            if (standalone && (error is TransportInterrupted || acknowledgementTimedOut)) {
                return SessionEnd.TransportInterrupted
            }
        } finally {
            wifiObservation?.close()
            val live = liveStatus.value
            if (live != null && live.binding == binding) {
                setStatus(live.binding, AssistantToolboxStatus.Connection.Idle, live.status.lastFailure)
            }
            active.unlock()
        }
        return SessionEnd.Terminal
    }

    private fun setStatus(binding: OpenClawNodeBinding, connection: AssistantToolboxStatus.Connection, failure: AssistantToolboxStatus.Failure? = null) {
        liveStatus.value = LiveStatus(binding, AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved, connection, failure))
    }

    private suspend fun runLink(
        binding: OpenClawNodeBinding,
        setup: OpenClawNodeSetup?,
        launcher: AndroidToolLauncher,
        pairingOnly: Boolean,
        lockscreenNavigationOnly: Boolean = false,
        standalone: Boolean = false,
        profileActions: Boolean = false,
        availability: () -> AssistantNodeLifecycle.Availability? = { null },
        requireCallScope: Boolean = false,
        recoveringTransport: Boolean = false,
        pendingCloses: ArrayDeque<String>? = null,
        useWifiObservation: (Boolean) -> Unit = {},
        onReady: (Boolean) -> Unit = {},
        onConnectionStatus: (AssistantToolboxStatus.Connection) -> Unit = {},
        isInvocationCurrent: () -> Boolean,
    ) = coroutineScope {
        suspend fun selected() = try {
            peers.resolve(binding.sessionId, binding.roomId, binding.peerDeviceId, propagateNetworkFailure = standalone)
                ?.takeIf { it.second == binding && (pairingOnly || it.first.networkNodeEnabled) }
        } catch (error: Exception) {
            throw error.asTransportError()
        }
        check(selected() != null && isInvocationCurrent())
        val sessionId = SessionId(binding.sessionId)
        val client = clients.getOrRestore(sessionId).getOrElse { throw it.asTransportError() }
        if (standalone) {
            check(!client.isShuttingDown)
            toolboxSyncRequest.update(sessionId)
        }
        val sync = if (standalone) client.syncService else null
        fun syncOffline() = sync?.syncState?.value == SyncState.Offline
        sync?.startSync()?.getOrElse { throw it.asTransportError(syncOffline()) }
        val room = client.getJoinedRoom(RoomId(binding.roomId)) ?: error("The assistant room is unavailable.")
        try {
            val peer = MatrixDevicePeer(UserId(binding.peerUserId), DeviceId(binding.peerDeviceId), requireVerified = true)
            val channel = channels.create(client, peer, setOf(MatrixNodeCarrier.EVENT_TYPE))
            suspend fun current() = selected() != null && isInvocationCurrent() && channel.isActive
            val carrier = MatrixNodeCarrier(binding.roomId, clock::elapsedRealtimeMs)
            suspend fun send(content: String) {
                channel.send(MatrixNodeCarrier.EVENT_TYPE, content).getOrElse {
                    throw it.asTransportError(syncOffline() && channel.isActive)
                }
            }
            var executing = false
            var invokeDeadline: OpenClawInvokeDeadline? = null
            fun canHandoff() = executing && !pairingOnly && isInvocationCurrent() && channel.isActive && (invokeDeadline?.remainingMs() ?: 0) > 0
            val executionLauncher = when {
                profileActions -> surface.forProfileInvocation(::canHandoff) {
                    synchronized(admission) {
                        standaloneRequest?.takeIf { it.binding == binding }?.foregroundCall
                    }?.invoke() == true
                }
                standalone -> StandaloneAndroidToolLauncher
                else -> surface.forInvocation(lockscreenNavigationOnly, ::canHandoff)
            }
            val allowedCommands = when {
                profileActions -> null
                standalone -> StandaloneAndroidToolLauncher.advertisedCommands
                lockscreenNavigationOnly -> setOf("maps.navigate", "location.get")
                else -> null
            }
            val catalogLauncher = if (standalone || lockscreenNavigationOnly) executionLauncher else launcher
            var catalogSettings: AssistantChat? = null
            var excludedStandardCommands = emptySet<String>()
            // Availability and current action grants are independent of the current app launch surface.
            val catalogSession = AndroidToolSession(toolbox, catalogLauncher, allowedCommands) {
                val chat = selected()?.first
                // Re-evaluate handlers on a settings change without querying the package manager on every watchdog tick.
                val excluded = if (!pairingOnly && !lockscreenNavigationOnly && (!standalone || profileActions)) {
                    if (chat != catalogSettings) {
                        excludedStandardCommands = toolTargets.excludedStandardCatalogCommands(chat)
                        catalogSettings = chat
                    }
                    excludedStandardCommands
                } else emptySet()
                val grants = chat.effectiveToolGrants(standalone) - excluded
                val approved = chat?.approvedWifiAccessPoints.orEmpty()
                val useWifi = !pairingOnly && !lockscreenNavigationOnly && AndroidToolCapabilities.NETWORK in grants && approved.isNotEmpty()
                useWifiObservation(useWifi)
                if (useWifi) {
                    if (wifi.current()?.accessPoint?.key in approved) grants else grants - AndroidToolCapabilities.NETWORK
                } else {
                    grants - AndroidToolCapabilities.NETWORK
                }
            }
            val executeSession = AndroidToolSession(toolbox, executionLauncher, allowedCommands) {
                val selection = selected()
                if (canHandoff()) {
                    selection?.first.effectiveToolGrants(standalone)
                } else {
                    emptySet()
                }
            }
            val connection = OpenClawNodeConnection(
                binding.gatewayId,
                BuildConfig.VERSION_NAME,
                identities,
                credentials,
                tools = { id -> OpenClawNodeTools(id, executeSession, catalogSession) },
                setup = setup,
                isCurrent = ::current,
                send = { frame -> send(carrier.frame(frame)) },
                elapsedRealtimeMs = clock::elapsedRealtimeMs,
                onPaired = {
                    if (setup != null) {
                        bindings.save(binding).getOrThrow()
                        liveStatus.value = null
                        pairingRevision.update { it + 1 }
                    }
                },
                renewReadLink = standalone,
                configuredNetworkCommands = {
                    val chat = if (profileActions) selected()?.first else null
                    val grants = chat.effectiveToolGrants(standalone)
                    if (chat?.approvedWifiAccessPoints.orEmpty().isEmpty() || AndroidToolCapabilities.NETWORK !in grants) {
                        emptySet()
                    } else {
                        toolbox.settingsGroups()[AndroidToolCapabilities.NETWORK].orEmpty()
                            .filter { AndroidToolCapabilities.allows(AndroidToolCapabilities.NETWORK, it, grants) }
                            .mapTo(sortedSetOf()) { it.command }
                    }
                },
            )
            // The SDK closes the encrypted channel when its receive flow ends.
            // Keep that flow alive through the bounded close, even on call cancellation.
            val subscription = CoroutineScope(coroutineContext + Job())
            val heartbeatReplies = MutableStateFlow(-1L)
            val incoming = channel.messages
                .map { carrier.receive(it.contentJson) }
                .filter {
                    // A tool invocation may be suspended while its result is being produced.
                    if (it is MatrixNodeCarrier.Incoming.Heartbeat) heartbeatReplies.update { last -> maxOf(last, it.sequence) }
                    it is MatrixNodeCarrier.Incoming.Frame || it == MatrixNodeCarrier.Incoming.Closed || it == MatrixNodeCarrier.Incoming.Invalid
                }
                .produceIn(subscription)
            val connectionMessages = Mutex()
            var callScopeConfirmed = false
            var supportsHeartbeat = false
            fun publishConnectionStatus() {
                if (!executing) return
                val status = if (channel.isActive && connection.acceptsInvocations) {
                    AssistantToolboxStatus.Connection.Connected
                } else {
                    AssistantToolboxStatus.Connection.Connecting
                }
                onConnectionStatus(status)
            }

            var lastAvailability: AssistantNodeLifecycle.Availability? = null
            suspend fun reportAvailability() {
                if (!profileActions || connection.phase.value != OpenClawNodeConnection.Phase.Ready) return
                val state = availability() ?: return
                val previous = lastAvailability
                if (state == previous) return
                if (state.wakes.isEmpty()) {
                    connection.reportWakeState(state.foreground)
                } else {
                    for (wake in state.wakes) {
                        if (previous?.foreground == state.foreground && wake in previous.wakes) continue
                        val remaining = wake.expiresAtMs - clock.elapsedRealtimeMs()
                        if (remaining > 0) connection.reportWakeState(state.foreground, wake.eventId, remaining)
                    }
                }
                lastAvailability = state
            }

            suspend fun receiveFrame(): Boolean {
                val frame = incoming.nextFrame()
                return connectionMessages.withLock {
                    // Drain any queued frames without using a detached channel; its failure follows them.
                    if (!channel.isActive) return@withLock false
                    if (connection.phase.value == OpenClawNodeConnection.Phase.AwaitingChallenge) {
                        // The ordered carrier requires a challenge from the pinned peer as its first frame.
                        check(frame.value["type"] == JsonPrimitive("event") && frame.value["event"] == JsonPrimitive("connect.challenge"))
                        val payload = frame.value["payload"] as? JsonObject
                        supportsHeartbeat = payload?.get("matrixCarrierHeartbeat") == JsonPrimitive(true)
                        callScopeConfirmed = payload?.get("matrixForegroundCallsOnly") == JsonPrimitive(true)
                        if (profileActions && payload?.get("matrixProfileActions") != JsonPrimitive(true)) throw ForegroundScopeUnconfirmed()
                        if (requireCallScope && !callScopeConfirmed) throw ForegroundScopeUnconfirmed()
                        if (standalone && !profileActions && callScopeConfirmed && payload?.get("matrixSupportsProfileActions") == JsonPrimitive(true)) {
                            throw ProfileActionsSupported()
                        }
                    }
                    invokeDeadline = frame.deadline
                    try {
                        connection.receive(frame.value, frame.deadline)
                    } finally {
                        invokeDeadline = null
                    }
                    publishConnectionStatus()
                    connection.canRenewReadLink()
                }
            }
            val watchdog = launch {
                while (true) {
                    delay(1.seconds)
                    check(selected() != null && isInvocationCurrent()) { "The assistant selection or verification changed." }
                    // The receive flow owns the reason for detachment, including verification loss.
                    if (channel.isActive) connectionMessages.withLock {
                        reportAvailability()
                        connection.refreshNetworkTool()
                        publishConnectionStatus()
                    }
                }
            }
            val trust = launch {
                room.identityStateChangesFlow.collect { changes ->
                    check(changes.none { it.userId.value == binding.peerUserId && it.identityState != IdentityState.Verified }) {
                        "The peer verification changed."
                    }
                }
            }
            var heartbeatJob: Job? = null
            try {
                var stageBeforeHandshake: String? = "device subscription"
                try {
                    withTimeout(if (recoveringTransport) 20.seconds else 90.seconds) {
                        channel.awaitReady()
                        stageBeforeHandshake = "peer verification"
                        check(current())
                        // A lost receive channel may have left an old link registered with the gateway.
                        stageBeforeHandshake = "carrier send"
                        pendingCloses?.forEach { send(it) }
                        send(carrier.open(profileActions))
                        stageBeforeHandshake = null
                        while (connection.phase.value != OpenClawNodeConnection.Phase.Ready) {
                            receiveFrame()
                        }
                        pendingCloses?.clear()
                    }
                } catch (error: TimeoutCancellationException) {
                    Timber.w("Matrix Node handshake timed out at %s", stageBeforeHandshake ?: connection.phase.value.name)
                    throw error
                }
                executing = !pairingOnly
                if (!pairingOnly) {
                    if (supportsHeartbeat) {
                        heartbeatJob = launch {
                            var sequence = 0L
                            while (true) {
                                val probe = sequence++
                                val reply = withTimeoutOrNull(25.seconds) {
                                    send(carrier.heartbeat(probe))
                                    heartbeatReplies.first { it == probe }
                                }
                                if (reply == null) {
                                    Timber.w("Matrix Node heartbeat timed out")
                                    throw TransportInterrupted()
                                }
                                delay(25.seconds)
                            }
                        }
                    }
                    onReady(callScopeConfirmed || profileActions)
                    connectionMessages.withLock {
                        reportAvailability()
                        publishConnectionStatus()
                    }
                    while (!receiveFrame()) {
                        // The connection owns the decision to drain and renew this read link.
                    }
                }
            } finally {
                executing = false
                if (!pairingOnly) onConnectionStatus(AssistantToolboxStatus.Connection.Idle)
                heartbeatJob?.cancel()
                watchdog.cancel()
                trust.cancel()
                try {
                    withContext(NonCancellable) {
                        connectionMessages.withLock { connection.close() }
                        carrier.close()?.let { close ->
                            pendingCloses?.let {
                                if (it.size == MAX_PENDING_CLOSES) it.removeFirst()
                                it.addLast(close)
                            }
                            runCatching { withTimeout(3.seconds) { channel.send(MatrixNodeCarrier.EVENT_TYPE, close) } }
                        }
                    }
                } finally {
                    subscription.cancel()
                }
            }
        } finally {
            room.close()
        }
    }

    private suspend fun ReceiveChannel<MatrixNodeCarrier.Incoming>.nextFrame(): MatrixNodeCarrier.Incoming.Frame {
        val received = receiveCatching()
        if (received.isClosed) throw (received.exceptionOrNull()?.asTransportError() ?: TransportInterrupted())
        return when (val message = received.getOrNull()) {
            is MatrixNodeCarrier.Incoming.Frame -> message
            else -> error("The verified native node link ended.")
        }
    }

    private fun Throwable.asTransportError(offline: Boolean = false): Throwable = when {
        this is CancellationException -> this
        this is IOException || isNetworkError() || offline -> TransportInterrupted(this)
        else -> this
    }

    private companion object {
        val TRANSPORT_RETRY_DELAYS = listOf(2.seconds, 5.seconds, 10.seconds, 20.seconds, 40.seconds, 60.seconds)
        val STABLE_LINK = 30.seconds
        const val MAX_PENDING_CLOSES = 4
    }
}

internal fun AssistantChat?.effectiveToolGrants(standalone: Boolean): Set<String> = this?.let { chat ->
    val networkGrants = if (chat.networkNodeEnabled && chat.goEChargerSerials.isNotEmpty() &&
        AndroidToolCapabilities.NETWORK in chat.toolCapabilities
    ) {
        chat.toolCapabilities.intersect(networkNodeCapabilities)
    } else {
        emptySet()
    }
    val toolboxGrants = if (chat.toolboxEnabled) {
        (chat.toolCapabilities - networkNodeCapabilities) + chat.toolApps.values.flatten().filter { it.enabled }.flatMap { it.commands }
    } else {
        emptySet()
    }
    if (!standalone) {
        networkGrants + toolboxGrants
    } else {
        val readGrants = if (AndroidToolCapabilities.DEVICE in toolboxGrants) toolboxGrants else toolboxGrants - "device.sensors.read"
        networkGrants + readGrants + AndroidToolCapabilities.DEVICE + "device.status"
    }
}.orEmpty()

private val networkNodeCapabilities = setOf(
    AndroidToolCapabilities.NETWORK,
    AndroidToolCapabilities.NETWORK_DEVICE_STOP,
    "${AndroidToolCapabilities.NETWORK_DEVICE_READ}.disabled",
    "${AndroidToolCapabilities.NETWORK_DEVICE_READ_V2}.disabled",
)

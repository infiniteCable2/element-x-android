/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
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
import io.element.android.features.androidtoolbox.impl.ApprovedWifiAccess
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannelFactory
import io.element.android.libraries.matrix.api.device.EncryptedDeviceMessage
import io.element.android.libraries.matrix.api.device.MatrixDevicePeer
import io.element.android.libraries.matrix.api.encryption.identity.IdentityState
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.x.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
    private val surface: AssistantToolSurface,
    private val clock: AssistantNodeClock,
    private val wifi: ApprovedWifiAccess,
) : AssistantNodePairing {
    private val active = Mutex()
    private val pairingRevision = MutableStateFlow(0L)
    private val liveStatus = MutableStateFlow<LiveStatus?>(null)

    internal fun observeStatus(chat: AssistantChat) = combine(
        pairingRevision.map { bindings.load() },
        liveStatus,
    ) { saved, live ->
        val binding = saved.getOrNull()?.takeIf { it.sessionId == chat.sessionId.value && it.roomId == chat.roomId.value }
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
        isInvocationCurrent: (String, String) -> Boolean,
    ) {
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
            val selected = bindings.load().getOrThrow()?.takeIf { it.sessionId == sessionId && it.roomId == roomId } ?: return
            binding = selected
            if (!isInvocationCurrent(selected.peerUserId, selected.peerDeviceId)) return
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
                        useWifiObservation = ::useWifiObservation,
                        onReady = { setStatus(selected, AssistantToolboxStatus.Connection.Connected) },
                    ) {
                        isInvocationCurrent(selected.peerUserId, selected.peerDeviceId)
                    }
                    break
                } catch (_: OpenClawNodeConnection.NetworkToolRequiresReconnect) {
                    setStatus(selected, AssistantToolboxStatus.Connection.Connecting)
                }
            }
        } catch (_: TimeoutCancellationException) {
            binding?.takeIf { isInvocationCurrent(it.peerUserId, it.peerDeviceId) }?.let {
                setStatus(it, AssistantToolboxStatus.Connection.Idle, AssistantToolboxStatus.Failure.TimedOut)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Toolbox failure does not end a healthy voice call or invent a Talk status.
            binding?.takeIf { isInvocationCurrent(it.peerUserId, it.peerDeviceId) }?.let {
                val failure = if (error is OpenClawNodeConnection.ConnectionRejected) {
                    AssistantToolboxStatus.Failure.Rejected
                } else {
                    AssistantToolboxStatus.Failure.Unavailable
                }
                setStatus(it, AssistantToolboxStatus.Connection.Idle, failure)
            }
        } finally {
            wifiObservation?.close()
            val live = liveStatus.value
            if (live != null && live.binding == binding) {
                setStatus(live.binding, AssistantToolboxStatus.Connection.Idle, live.status.lastFailure)
            }
            active.unlock()
        }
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
        useWifiObservation: (Boolean) -> Unit = {},
        onReady: () -> Unit = {},
        isInvocationCurrent: () -> Boolean,
    ) = coroutineScope {
        suspend fun selected() = peers.resolve(binding.sessionId, binding.roomId, binding.peerDeviceId)?.takeIf { it.second == binding }
        check(selected() != null && isInvocationCurrent())
        val client = clients.getOrRestore(SessionId(binding.sessionId)).getOrThrow()
        val room = client.getJoinedRoom(RoomId(binding.roomId)) ?: error("The assistant room is unavailable.")
        try {
            val peer = MatrixDevicePeer(UserId(binding.peerUserId), DeviceId(binding.peerDeviceId), requireVerified = true)
            val channel = channels.create(client, peer, setOf(MatrixNodeCarrier.EVENT_TYPE))
            suspend fun current() = selected() != null && isInvocationCurrent() && channel.isActive
            val carrier = MatrixNodeCarrier(binding.roomId, clock::elapsedRealtimeMs)
            var executing = false
            var invokeDeadline: OpenClawInvokeDeadline? = null
            fun canHandoff() = executing && !pairingOnly && isInvocationCurrent() && channel.isActive && (invokeDeadline?.remainingMs() ?: 0) > 0
            val executionLauncher = surface.forInvocation(lockscreenNavigationOnly, ::canHandoff)
            val allowedCommands = if (lockscreenNavigationOnly) setOf("maps.navigate") else null
            // Catalog describes opted-in installed tools. Execution independently needs this live assistant attempt.
            val catalogSession = AndroidToolSession(toolbox, launcher, allowedCommands) {
                val chat = selected()?.first
                val grants = chat.effectiveToolGrants()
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
                    selection?.first.effectiveToolGrants()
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
                send = { frame -> channel.send(MatrixNodeCarrier.EVENT_TYPE, carrier.frame(frame)).getOrThrow() },
                onPaired = {
                    if (setup != null) {
                        bindings.save(binding).getOrThrow()
                        liveStatus.value = null
                        pairingRevision.update { it + 1 }
                    }
                },
            )
            // The SDK closes the encrypted channel when its receive flow ends.
            // Keep that flow alive through the bounded close, even on call cancellation.
            val subscription = CoroutineScope(coroutineContext + Job())
            val incoming = channel.messages.produceIn(subscription)
            val connectionMessages = Mutex()
            suspend fun receiveFrame() {
                val frame = incoming.nextFrame(carrier)
                connectionMessages.withLock {
                    invokeDeadline = frame.deadline
                    try {
                        connection.receive(frame.value, frame.deadline)
                    } finally {
                        invokeDeadline = null
                    }
                }
            }
            val watchdog = launch {
                while (true) {
                    delay(1.seconds)
                    check(current()) { "The assistant selection or verification changed." }
                    connectionMessages.withLock { connection.refreshNetworkTool() }
                }
            }
            val trust = launch {
                room.identityStateChangesFlow.collect { changes ->
                    check(changes.none { it.userId.value == binding.peerUserId && it.identityState != IdentityState.Verified }) {
                        "The peer verification changed."
                    }
                }
            }
            try {
                withTimeout(90.seconds) {
                    channel.awaitReady()
                    check(current())
                    channel.send(MatrixNodeCarrier.EVENT_TYPE, carrier.open()).getOrThrow()
                    while (connection.phase.value != OpenClawNodeConnection.Phase.Ready) {
                        receiveFrame()
                    }
                }
                executing = !pairingOnly
                if (!pairingOnly) {
                    onReady()
                    while (true) receiveFrame()
                }
            } finally {
                executing = false
                watchdog.cancel()
                trust.cancel()
                try {
                    withContext(NonCancellable) {
                        connectionMessages.withLock { connection.close() }
                        runCatching { withTimeout(3.seconds) { carrier.close()?.let { channel.send(MatrixNodeCarrier.EVENT_TYPE, it) } } }
                    }
                } finally {
                    subscription.cancel()
                }
            }
        } finally {
            room.close()
        }
    }

    private suspend fun ReceiveChannel<EncryptedDeviceMessage>.nextFrame(
        carrier: MatrixNodeCarrier,
    ): MatrixNodeCarrier.Incoming.Frame {
        while (true) {
            when (val message = carrier.receive(receive().contentJson)) {
                is MatrixNodeCarrier.Incoming.Frame -> return message
                MatrixNodeCarrier.Incoming.Ignored -> Unit
                else -> error("The verified native node link ended.")
            }
        }
    }
}

private fun AssistantChat?.effectiveToolGrants(): Set<String> = this?.let { chat ->
    val grants = chat.toolCapabilities + chat.toolApps.values.flatten().filter { it.enabled }.flatMap { it.commands }
    if (chat.networkNodeEnabled && chat.goEChargerSerials.isNotEmpty() && AndroidToolCapabilities.NETWORK in chat.toolCapabilities) grants
    else grants - AndroidToolCapabilities.NETWORK
}.orEmpty()

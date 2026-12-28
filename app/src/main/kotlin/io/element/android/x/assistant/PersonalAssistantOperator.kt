/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceTokenSlot
import io.element.android.features.androidtoolbox.api.OpenClawOperatorIdentities
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorPublicIdentity
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.assistant.impl.EnrollmentLink
import io.element.android.features.assistant.impl.InvitationChatMissing
import io.element.android.features.assistant.impl.InvitationReturn
import io.element.android.features.assistant.impl.MatrixOperatorConnection
import io.element.android.features.assistant.impl.VerifiedOperatorLinks
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannelFactory
import io.element.android.libraries.matrix.api.device.MatrixDevicePeer
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.sessionstorage.api.SessionStore
import io.element.android.x.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only an explicit user action can invite a peer. An unavailable lookup is not an empty lookup. */
internal suspend fun MatrixClient.createMissingInvitationChat(account: SessionId, peer: UserId, assertCurrent: suspend () -> Unit): RoomId {
    check(sessionId == account && peer != account)
    assertCurrent()
    findDM(peer).getOrThrow()?.let { return it }
    assertCurrent()
    val created = createDM(peer, isEncrypted = true).getOrThrow()
    check(created.value.isNotBlank())
    return created
}

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class DefaultVerifiedOperatorLinks(
    preferences: AppPreferencesStore,
    private val directory: AssistantDirectory,
    private val capability: AssistantChatCapability,
    private val sessions: SessionStore,
    private val lockScreen: LockScreenService,
    private val clients: MatrixClientProvider,
    private val channels: EncryptedDeviceChannelFactory,
    private val identities: OpenClawOperatorIdentities,
    private val credentials: OpenClawDeviceAuthStore,
) : VerifiedOperatorLinks {
    private val selection = AssistantChatResolver(preferences, sessions, lockScreen)

    override fun managementChanges(account: SessionId) = combine(
        sessions.managementLoginChanges(account),
        directory.navigation(account).map { it.visible to it.main }.distinctUntilChanged(),
        lockScreen.lockState,
        lockScreen.isSetupRequired().distinctUntilChanged(),
    ) { _, _, _, _ -> Unit }

    override suspend fun managementTarget(account: SessionId): OperatorTarget? {
        val login = sessions.getLatestSession().forManagement(account) ?: return null
        val target = currentTarget(account) ?: return null
        if (!directory.navigation(account).first().visible) return null
        return target.takeIf { sameManagementLogin(login, sessions.getLatestSession().forManagement(account)) }
    }

    override suspend fun currentTarget(account: SessionId): OperatorTarget? {
        val resolved = selection.resolveOperator { directory.navigation(account).first().main }
        val chat = (resolved as? AssistantChatState.Ready)?.chat?.takeIf { it.sessionId == account } ?: return null
        val peer = chat.confirmedAssistantUserId ?: return null
        val device = chat.confirmedAssistantDeviceId ?: return null
        return OperatorTarget(chat.sessionId, chat.roomId, UserId(peer), DeviceId(device))
    }

    // A native session hint cannot attest the device behind a particular message.
    override fun needsInvitationSessionVerification(account: SessionId): Flow<Boolean> = flow {
        val login = sessions.getLatestSession().forManagement(account) ?: return@flow
        val client = clients.getOrNull(account) ?: return@flow
        if (client.sessionId != account || client.deviceId.value != login.deviceId) return@flow
        emitAll(
            combine(sessions.managementLoginChanges(account), client.sessionVerificationService.needsSessionVerification) { _, needed ->
                needed && sameManagementLogin(login, sessions.getLatestSession().forManagement(account))
            }.distinctUntilChanged()
        )
    }.catch { emit(false) }

    override val invitationReturn = InvitationReturn()

    override suspend fun invitationDevice(account: SessionId): DeviceId {
        check(selection.canUseInvitation(account))
        val client = clients.getOrRestore(account).getOrThrow()
        check(client.sessionId == account && selection.canUseInvitation(account))
        return client.deviceId
    }

    private val creation = Mutex()

    override suspend fun createInvitationChat(account: SessionId, peer: UserId, localDevice: DeviceId) = creation.withLock {
        val client = clients.getOrRestore(account).getOrThrow()
        client.createMissingInvitationChat(account, peer) {
            check(client.deviceId == localDevice && selection.canUseInvitation(account))
        }
    }

    override suspend fun enrollment(account: SessionId, peer: UserId, device: DeviceId, boundRoom: RoomId?): EnrollmentLink {
        check(account != peer)
        val client = clients.getOrRestore(account).getOrThrow()
        check(client.sessionId == account)
        check(selection.canUseInvitation(account))
        // A second direct chat may become the default while the owner reviews this invitation.
        val room = boundRoom ?: client.findDM(peer).getOrThrow() ?: throw InvitationChatMissing()
        val chat = AssistantChat(account, room)
        val target = OperatorTarget(account, room, peer, device)
        check(selection.canOpenInvitation(chat))
        client.checkInvitationPeer(target)
        return EnrollmentLink(
            target = target,
            registerChat = { expected ->
                check(selection.canOpenInvitation(chat))
                val agent = checkNotNull(capability.identifyInvited(target))
                check(agent.agentId == expected && agent.chat.sessionId == account && agent.chat.roomId == room)
                check(agent.chat.confirmedAssistantUserId == peer.value && agent.chat.confirmedAssistantDeviceId == device.value)
                client.checkInvitationPeer(target)
                check(selection.canOpenInvitation(chat))
                check(directory.register(agent))
            },
        ) { connect(target) { check(selection.canOpenInvitation(chat)) } }
    }

    override suspend fun open(target: OperatorTarget): MatrixOperatorConnection =
        connect(target) { check(currentTarget(target.account) == target) }

    private suspend fun connect(target: OperatorTarget, checkSelection: suspend () -> Unit): MatrixOperatorConnection {
        checkSelection()
        val client = clients.getOrRestore(target.account).getOrThrow()
        check(client.sessionId == target.account && client.verifiedAssistantPeer(target.account, target.room, target.peer) == target.peer)
        val channel = channels.create(client, MatrixDevicePeer(target.peer, target.device, requireVerified = true), setOf(MatrixOperatorConnection.EVENT_TYPE))
        val signer = identities.forPeer(target.account.value, target.room.value, target.peer.value, target.device.value)
        return MatrixOperatorConnection(target, channel, signer, credentials, BuildConfig.VERSION_NAME) {
            checkSelection()
            check(client.verifiedAssistantPeer(target.account, target.room, target.peer) == target.peer)
        }
    }
}

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class PersonalAssistantOperator(
    private val links: VerifiedOperatorLinks,
    private val identities: OpenClawOperatorIdentities,
    private val credentials: OpenClawDeviceAuthStore,
) : AssistantOperatorAccess {
    private val connections = Mutex()

    override suspend fun currentTarget(account: SessionId): OperatorTarget? = links.currentTarget(account)

    override suspend fun isPaired(target: OperatorTarget): Boolean {
        val slot = OpenClawDeviceTokenSlot(target.device.value, publicIdentity(target).fingerprint, "operator")
        return credentials.loadEntry(slot).getOrThrow() != null
    }

    override suspend fun publicIdentity(target: OperatorTarget): OperatorPublicIdentity {
        check(currentTarget(target.account) == target)
        return identities.forPeer(target.account.value, target.room.value, target.peer.value, target.device.value)
            .loadOrCreate().getOrThrow().let { OperatorPublicIdentity(it.deviceId, it.publicKey) }
    }

    override suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean) {
        require(bootstrapToken.isNotBlank())
        connect(target, bootstrapToken, recoverPairing) {}
    }

    override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T = connect(target, null, false, action)

    private suspend fun <T> connect(
        target: OperatorTarget,
        bootstrap: String?,
        recoverPairing: Boolean,
        action: suspend (AssistantOperatorSession) -> T,
    ): T = connections.withLock {
        links.open(target).use(bootstrap, recoverPairing, action)
    }
}

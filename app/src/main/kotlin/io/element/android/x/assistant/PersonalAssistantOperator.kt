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
import io.element.android.features.assistant.impl.MatrixOperatorConnection
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannelFactory
import io.element.android.libraries.matrix.api.device.MatrixDevicePeer
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.sessionstorage.api.SessionStore
import io.element.android.x.BuildConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.first
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.sync.withLock

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class PersonalAssistantOperator(
    preferences: AppPreferencesStore,
    private val directory: AssistantDirectory,
    sessions: SessionStore,
    lockScreen: LockScreenService,
    private val clients: MatrixClientProvider,
    private val channels: EncryptedDeviceChannelFactory,
    private val identities: OpenClawOperatorIdentities,
    private val credentials: OpenClawDeviceAuthStore,
) : AssistantOperatorAccess {
    private val selection = AssistantChatResolver(preferences, sessions, lockScreen)
    private val connections = Mutex()

    override suspend fun currentTarget(account: SessionId): OperatorTarget? {
        val primary = directory.navigation(account).first().main ?: return null
        val resolved = selection.resolveOperator { primary }
        val chat = (resolved as? AssistantChatState.Ready)?.chat?.takeIf { it.sessionId == account } ?: return null
        val peer = chat.confirmedAssistantUserId ?: return null
        val device = chat.confirmedAssistantDeviceId ?: return null
        return OperatorTarget(chat.sessionId, chat.roomId, UserId(peer), DeviceId(device))
    }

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
        check(currentTarget(target.account) == target)
        val client = clients.getOrRestore(target.account).getOrThrow()
        check(client.verifiedAssistantPeer(target.account, target.room) == target.peer)
        val channel = channels.create(client, MatrixDevicePeer(target.peer, target.device, requireVerified = true), setOf(MatrixOperatorConnection.EVENT_TYPE))
        val signer = identities.forPeer(target.account.value, target.room.value, target.peer.value, target.device.value)
        MatrixOperatorConnection(target, channel, signer, credentials, BuildConfig.VERSION_NAME) {
            check(currentTarget(target.account) == target && client.verifiedAssistantPeer(target.account, target.room) == target.peer)
        }.use(bootstrap, recoverPairing, action)
    }
}

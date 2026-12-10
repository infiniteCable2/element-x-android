/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.androidtoolbox.api.OpenClawNodeBinding
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.encryption.identity.IdentityState
import io.element.android.libraries.matrix.api.exception.isNetworkError
import io.element.android.libraries.matrix.api.room.RoomMembershipState
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.sessionstorage.api.SessionStore
import kotlinx.coroutines.flow.first
import java.io.IOException

/** Personal user verification and a two-member encrypted DM are required independently of native node pairing. */
@SingleIn(AppScope::class)
@Inject
class AssistantNodePeerResolver(
    preferences: AppPreferencesStore,
    sessions: SessionStore,
    lockScreen: LockScreenService,
    private val clients: MatrixClientProvider,
    private val directory: AssistantDirectory,
) {
    private val resolver = AssistantChatResolver(preferences, sessions, lockScreen)

    suspend fun resolve(
        sessionId: String,
        roomId: String,
        deviceId: String,
        propagateNetworkFailure: Boolean = false,
    ): Pair<AssistantChat, OpenClawNodeBinding>? {
        if (deviceId.isBlank() || deviceId == "*" || deviceId.length > 255 || deviceId.any { it.isWhitespace() || it.isISOControl() }) return null
        val target = (resolver.resolveNode() as? AssistantChatState.Ready)?.chat ?: return null
        if (target.sessionId.value != sessionId || target.roomId.value != roomId) return null
        val primary = directory.navigation(target.sessionId).first().main ?: return null
        if (!primary.hasSameTargetAs(target) || primary.confirmedAssistantDeviceId != deviceId) return null
        val client = clients.getOrRestore(target.sessionId).getOrElse {
            if (propagateNetworkFailure && (it is IOException || it.isNetworkError())) throw it
            return null
        }
        val peer = client.verifiedAssistantMember(target.sessionId, target.roomId, propagateNetworkFailure) ?: return null
        if (peer.userId.value != primary.confirmedAssistantUserId) return null
        val selected = (resolver.resolveNode() as? AssistantChatState.Ready)?.chat ?: return null
        if (!selected.hasSameTargetAs(target) || directory.navigation(target.sessionId).first().main?.hasSameConfirmedAssistantAs(primary) != true) return null
        return selected to OpenClawNodeBinding(sessionId, roomId, peer.userId.value, deviceId)
    }
}

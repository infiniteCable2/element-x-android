// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.OrderedInputSupport
import kotlinx.coroutines.flow.first

@ContributesBinding(AppScope::class)
@Inject
class VerifiedOrderedInputSupport(
    private val directory: AssistantDirectory,
    private val capability: AssistantChatCapability,
) : OrderedInputSupport {
    override suspend fun forRoom(account: SessionId, room: RoomId): OrderedInputSupport.Route {
        val known = directory.navigation(account).first().chats[room] ?: return OrderedInputSupport.Route.OrdinaryChat
        val confirmed = capability.inspect(known)
        return if (confirmed?.orderedInput == true && known.hasSameConfirmedAssistantAs(confirmed.agent.chat)) {
            OrderedInputSupport.Route.VerifiedAssistant
        } else {
            OrderedInputSupport.Route.Unavailable
        }
    }
}

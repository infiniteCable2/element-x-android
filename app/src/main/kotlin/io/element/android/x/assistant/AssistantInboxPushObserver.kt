/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import io.element.android.features.assistant.impl.AssistantInbox
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.push.api.push.AssistantAttentionObserver

@ContributesIntoSet(AppScope::class)
class AssistantInboxPushObserver(private val inbox: AssistantInbox) : AssistantAttentionObserver {
    override fun onHint(account: SessionId, room: RoomId, peer: UserId) = inbox.onHint(account, room, peer)
}

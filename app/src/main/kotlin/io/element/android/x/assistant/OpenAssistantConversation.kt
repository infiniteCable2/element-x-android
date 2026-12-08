/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.content.Context
import android.content.Intent
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.assistant.impl.AssistantConversationOpener
import io.element.android.libraries.push.impl.intent.IntentProvider

@ContributesBinding(AppScope::class)
class OpenAssistantConversation(private val intents: IntentProvider) : AssistantConversationOpener {
    override fun openLocalTools(context: Context, target: OperatorTarget) {
        context.startActivity(Intent(context, AssistantSettingsActivity::class.java).apply {
            putExtra("sessionId", target.account.value)
            putExtra(AssistantSettingsActivity.OPEN_TOOLS, true)
        })
    }

    override fun open(context: Context, target: OperatorTarget) {
        context.startActivity(intents.getViewRoomIntent(target.account, target.room, threadId = null, eventId = null))
    }
}

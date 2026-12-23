/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.roomlist.LatestEventValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart

val LocalAssistantRoomAttention = staticCompositionLocalOf<Pair<RoomId, Int>?> { null }

@Composable
fun AssistantRoomAttention(client: MatrixClient, main: io.element.android.libraries.preferences.api.store.AssistantChat?, content: @Composable () -> Unit) {
    val account = client.sessionId
    val context = LocalContext.current
    val inbox = remember(context) { context.bindings<AssistantConsoleBindings>().assistantInbox() }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(account, owner, inbox, main?.roomId, main?.confirmedAssistantUserId, main?.confirmedAssistantDeviceId) {
        if (main == null) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val events = client.roomListService.allRooms.summaries.map { rooms ->
                val target = inbox.state.value.target?.takeIf { it.account == account }
                val event = rooms.firstOrNull { it.roomId == target?.room }?.latestEvent as? LatestEventValue.Remote
                event?.takeIf { it.senderId == target?.peer }?.timestamp
            }.distinctUntilChanged().drop(1).filter { it != null }.map { Unit }
            val pushes = inbox.changes.filter { it.account == account }.map { Unit }
            merge(events, pushes).onStart { emit(Unit) }.conflate().collect { inbox.refresh(account) }
        }
    }
    val state by inbox.state.collectAsState()
    val count = state.items?.count ?: 0
    val target = state.target?.takeIf {
        main != null && it.account == account && it.room == main.roomId && it.peer.value == main.confirmedAssistantUserId && it.device.value == main.confirmedAssistantDeviceId
    }
    val items = state.items
    LaunchedEffect(target, items) {
        if (target == null || items == null) return@LaunchedEffect
        val next = (items.approvals.map { it.expiresAtMillis } + items.questions.map { it.expiresAtMillis }).minOrNull() ?: return@LaunchedEffect
        delay((next - System.currentTimeMillis()).coerceAtLeast(0L))
        inbox.discardExpired(target, System.currentTimeMillis())
    }
    val room = target?.takeIf { count > 0 }?.room
    CompositionLocalProvider(LocalAssistantRoomAttention provides room?.let { it to count }, content = content)
}

@Composable
fun AssistantInboxShortcut(account: SessionId) {
    val activeRoom = LocalAssistantRoomAttention.current?.first ?: return
    val context = LocalContext.current
    val inbox = remember(context) { context.bindings<AssistantConsoleBindings>().assistantInbox() }
    val state by inbox.state.collectAsState()
    val target = state.target?.takeIf { it.account == account && it.room == activeRoom } ?: return
    val items = state.items ?: return
    if (items.count == 0) return
    Text(
        stringResource(R.string.work_input), Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        style = ElementTheme.typography.fontBodyMdMedium, color = ElementTheme.colors.textSecondary,
    )
    PendingRequestsButton(items.count) {
        val approval = items.approvals.singleOrNull()?.takeIf { items.count == 1 }
        if (approval != null) {
            AssistantConsoleNavigation.review(context, target, approval.ref)
        } else if (items.count == 1 && items.questions.isNotEmpty()) {
            AssistantConsoleNavigation.question(context, target, items.questions.single().id)
        } else {
            val request = items.pairings.singleOrNull()?.takeIf { items.count == 1 && it.requestId != null }
            if (request != null) AssistantConsoleNavigation.pairing(context, target, request)
            else AssistantConsoleNavigation.open(context, account)
        }
    }
}

@Composable
fun PendingRequestsButton(count: Int, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
        color = ElementTheme.colors.iconAccentPrimary.copy(alpha = 0.1f),
        onClick = onClick,
    ) {
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            androidx.compose.material3.Icon(
                io.element.android.compound.tokens.generated.CompoundIcons.Check(),
                contentDescription = null, tint = ElementTheme.colors.iconAccentPrimary,
            )
            Text(
                text = stringResource(if (count == 1) R.string.screen_assistant_pending_one else R.string.screen_assistant_pending_many, count),
                modifier = Modifier.padding(start = 12.dp), color = ElementTheme.colors.textPrimary,
                style = ElementTheme.typography.fontBodyLgMedium,
            )
        }
    }
}

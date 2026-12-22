// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.assistant.api.JobStatus
import io.element.android.features.assistant.api.PersonalJob
import io.element.android.features.assistant.api.PersonalWork
import io.element.android.features.assistant.api.WorkSource
import io.element.android.features.assistant.api.WorkView
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.roomlist.RoomSummary
import io.element.android.libraries.preferences.api.store.AssistantNavigationState
import io.element.android.libraries.preferences.api.store.AssistantProgressSource
import kotlinx.coroutines.flow.collectLatest

data class WorkRoom(val id: RoomId, val name: String, val view: WorkView)

@Composable
fun workRooms(
    account: SessionId,
    navigation: AssistantNavigationState?,
    rooms: List<RoomSummary>,
    source: AssistantProgressSource,
): List<WorkRoom> {
    if (navigation?.visible != true) return emptyList()
    val owner = LocalLifecycleOwner.current
    return rooms.filter { navigation.contains(it) && it.info.invitedMembersCount == 0L }.mapNotNull { room ->
        val id = room.roomId
        key(account, id, navigation.chats[id]) {
            var view by remember { mutableStateOf(WorkView()) }
            LaunchedEffect(owner, source) {
                owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    try {
                        source.observe(account, id).collectLatest { route ->
                            view = WorkView()
                            if (route is PersonalWork && route.chat.hasSameConfirmedAssistantAs(navigation.chats.getValue(id))) {
                                route.work.collect { view = it }
                            }
                        }
                    } finally {
                        view = WorkView()
                    }
                }
            }
            if (view.available) WorkRoom(id, room.info.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.work_assistant), view) else null
        }
    }
}

fun PersonalJob.statusLabel(): Int = if (!confirmed) R.string.work_uncertain else when (status) {
    JobStatus.RUNNING -> R.string.work_running
    JobStatus.WAITING -> R.string.work_waiting
    JobStatus.NEEDS_INPUT -> R.string.work_input
    JobStatus.SCHEDULED -> R.string.work_planned
    JobStatus.COMPLETED -> R.string.work_completed
    JobStatus.FAILED -> R.string.work_failed
    JobStatus.CANCELLED -> R.string.work_cancelled
    JobStatus.UNKNOWN -> R.string.work_unassigned
    JobStatus.JOINED -> R.string.work_added
}

@Composable
fun PersonalJob.displayTitle(): String = title ?: stringResource(
    when (source) {
        WorkSource.MATRIX -> R.string.work_matrix
        WorkSource.SESSION -> R.string.work_session
        WorkSource.SUBAGENT -> R.string.work_subagent
        WorkSource.MEDIA -> R.string.work_media
        WorkSource.CRON -> R.string.work_cron
        WorkSource.DEVELOPMENT -> R.string.work_development
        WorkSource.TALK -> R.string.work_talk
    }
)

@Composable
fun WorkLine(title: String, subtitle: String?, busy: Boolean, compact: Boolean = false, onClick: () -> Unit) {
    val colors = ElementTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.iconAccentPrimary)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = ElementTheme.typography.fontBodyMdMedium, color = colors.textPrimary, maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
            if (subtitle != null && !compact) {
                Text(subtitle, style = ElementTheme.typography.fontBodySmRegular, color = colors.textSecondary)
            }
        }
        Icon(CompoundIcons.ChevronRight(), contentDescription = null, tint = colors.iconSecondary)
    }
}

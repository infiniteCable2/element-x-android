// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.assistant.api.JobStatus
import io.element.android.features.assistant.impl.AssistantHomeContent
import io.element.android.features.assistant.impl.WorkLine
import io.element.android.features.assistant.impl.displayTitle
import io.element.android.features.assistant.impl.statusLabel
import io.element.android.features.assistant.impl.workRooms
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.roomlist.RoomSummary
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantProgressSource
import io.element.android.x.R
import io.element.android.features.assistant.impl.R as WorkR

@ContributesBinding(AppScope::class)
class AssistantHomeScreen(
    private val directory: AssistantDirectory,
    private val workSource: AssistantProgressSource,
    private val activityLabel: io.element.android.features.assistant.impl.AssistantActivityLabel,
    private val preferences: AppPreferencesStore,
) : AssistantHomeContent {
    @Composable
    override fun Render(
        client: MatrixClient, list: LazyListState, add: () -> Unit, openSettings: () -> Unit,
        openWork: (RoomId?, String?) -> Unit,
        conversation: @Composable (RoomSummary, Boolean, String?) -> Unit,
    ) {
        val account = client.sessionId
        val context = LocalContext.current
        val voice by remember { preferences.getAndroidAssistantChatFlow() }.collectAsState(initial = null)
        val rooms by client.roomListService.allRooms.summaries.collectAsState(initial = emptyList())
        val navigation by remember(account) { directory.navigation(account) }.collectAsState(initial = null)
        val primary = navigation?.main
        val conversations = remember(rooms, navigation) {
            rooms.filter { navigation?.contains(it) == true }.sortedByDescending { it.latestEventTimestamp }
        }
        LaunchedEffect(account, voice?.roomId, voice?.confirmedAssistantUserId, voice?.confirmedAssistantDeviceId) {
            voice?.takeIf { it.sessionId == account && it.confirmedAssistantDeviceId != null }?.let {
                directory.register(ConfirmedAgent(it, null))
            }
        }

        fun settings(page: String) {
            if (page == "gateway") {
                io.element.android.features.assistant.impl.AssistantConsoleNavigation.open(context, account, devices = true)
                return
            }
            context.startActivity(Intent(context, AssistantSettingsActivity::class.java).putExtra("sessionId", account.value)
                .putExtra("page", page).putExtra(AssistantSettingsActivity.OPEN_TOOLS, page == "tools"))
        }

        val previousNode by remember { preferences.getAssistantChatFlow() }.collectAsState(initial = null)
        val previousOperator by remember(account) { directory.operator(account) }.collectAsState(initial = null)
        val needsReview = primary != null && (previousNode?.let { it.sessionId == account && !it.hasSameTargetAs(primary) } == true ||
            previousOperator?.hasSameConfirmedAssistantAs(primary) == false)
        val work = workRooms(account, navigation, conversations, workSource)
        val preview = work.flatMap { agent ->
            agent.view.jobs.filter { it.active }.map { agent to it }
        }.sortedByDescending { it.second.updated ?: it.second.started ?: 0L }.take(2)
        AssistantHomeList(list, conversations, primary, navigation != null, add, ::settings,
            review = openSettings.takeIf { needsReview }, beforeChats = {
                if (preview.isNotEmpty()) item(key = "work-header") {
                    Text(
                        stringResource(WorkR.string.work_current), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = ElementTheme.typography.fontBodyMdMedium, color = ElementTheme.colors.textSecondary,
                    )
                }
                items(preview, key = { (agent, job) -> "work-${agent.id.value}-${job.id}" }) { (agent, job) ->
                    WorkLine(
                        job.displayTitle(), agent.name + " · " + stringResource(job.statusLabel()), job.status == JobStatus.RUNNING,
                    ) { openWork(agent.id, job.id) }
                }
                if (work.isNotEmpty()) item(key = "work-all") {
                    WorkLine(stringResource(WorkR.string.work_all), null, false) { openWork(null, null) }
                    io.element.android.libraries.designsystem.theme.components.HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                }
            }) { room, main ->
            val hidden = work.any { it.id == room.roomId }
            conversation(room, main, if (hidden) null else activityLabel.title(account, room.roomId))
        }
    }
}

@Composable
internal fun AssistantHomeList(
    list: LazyListState,
    rooms: List<RoomSummary>,
    main: AssistantChat?,
    ready: Boolean,
    add: () -> Unit,
    settings: (String) -> Unit,
    review: (() -> Unit)?,
    beforeChats: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {},
    conversation: @Composable (RoomSummary, Boolean) -> Unit,
) {
    LazyColumn(state = list, contentPadding = PaddingValues(bottom = 104.dp)) {
        if (rooms.isEmpty() && ready) item {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.assistant_primary_empty), style = ElementTheme.typography.fontHeadingSmMedium)
                Text(stringResource(R.string.assistant_primary_hint), Modifier.padding(vertical = 12.dp), textAlign = TextAlign.Center)
                AssistantSetupButton(text = stringResource(R.string.assistant_add_title), onClick = add, modifier = Modifier.fillMaxWidth())
            }
        }
        beforeChats()
        items(rooms, key = { it.roomId.value }) { room -> conversation(room, room.roomId == main?.roomId) }
        if (rooms.any { it.roomId == main?.roomId }) {
            item { io.element.android.libraries.designsystem.theme.components.HorizontalDivider(Modifier.padding(horizontal = 16.dp)) }
            item { SettingsItem(R.string.screen_assistant_settings_voice, leading = CompoundIcons.MicOn()) { settings("voice") } }
            item { SettingsItem(R.string.assistant_home_phone, leading = CompoundIcons.Mobile()) { settings("tools") } }
            item { SettingsItem(R.string.assistant_home_gateway, leading = CompoundIcons.Computer()) { settings("gateway") } }
        }
        if (review != null) item {
            SettingsItem(R.string.assistant_review_targets, stringResource(R.string.assistant_review_targets_detail), onClick = review)
        }
    }
}

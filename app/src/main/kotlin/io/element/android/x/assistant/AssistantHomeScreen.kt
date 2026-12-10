// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.libraries.designsystem.theme.components.Button
import io.element.android.features.assistant.impl.AssistantHomeContent
import io.element.android.libraries.core.extensions.runCatchingExceptions
import io.element.android.libraries.designsystem.components.avatar.Avatar
import io.element.android.libraries.designsystem.components.avatar.AvatarData
import io.element.android.libraries.designsystem.components.avatar.AvatarSize
import io.element.android.libraries.designsystem.components.avatar.AvatarType
import io.element.android.libraries.designsystem.components.list.ListItemContent
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.IconSource
import io.element.android.libraries.designsystem.theme.components.ListItem
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.designsystem.theme.components.TextButton
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.room.CurrentUserMembership
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.x.R
import kotlinx.coroutines.launch
import java.io.IOException

@ContributesBinding(AppScope::class)
class AssistantHomeScreen(
    private val directory: AssistantDirectory,
    private val capabilities: AssistantChatCapability,
    private val preferences: AppPreferencesStore,
) : AssistantHomeContent {
    @Composable
    override fun Render(client: MatrixClient, list: LazyListState, connect: Boolean, dismiss: () -> Unit, openChat: (RoomId) -> Unit) {
        val account = client.sessionId
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val agents by remember(account) { directory.agents(account) }.collectAsState(initial = emptyList())
        val voice by remember { preferences.getAndroidAssistantChatFlow() }.collectAsState(initial = null)
        val rooms by client.roomListService.allRooms.summaries.collectAsState(initial = emptyList())
        val candidates = remember(rooms) {
            rooms.filter {
                it.info.currentUserMembership == CurrentUserMembership.JOINED && it.info.isDirect &&
                    it.info.isEncrypted == true && it.info.joinedMembersCount == 2L
            }
        }
        val navigation by remember(account) { directory.navigation(account) }.collectAsState(initial = null)
        val primary = navigation?.main
        val visibleAgents = remember(agents, candidates, navigation) {
            val roomsById = candidates.filter { navigation?.contains(it) == true }.associateBy { it.roomId }
            (agents + listOfNotNull(primary?.let { ConfirmedAgent(it, null) })).distinctBy { it.chat.roomId }.mapNotNull { agent ->
                roomsById[agent.chat.roomId]?.let { room ->
                    AgentRow(agent, room.settingsName(), room.info.avatarUrl ?: room.info.heroes.firstOrNull()?.avatarUrl)
                }
            }.sortedBy { it.name }
        }
        var pending by remember(account) { mutableStateOf(false) }
        var feedback by remember(account) { mutableStateOf<Int?>(null) }
        LaunchedEffect(account, voice) {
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

        var conflict by remember(account) { mutableStateOf<Pair<ConfirmedAgent, Set<ConfirmedAgent>>?>(null) }

        var picking by rememberSaveable(account.value) { mutableStateOf<AssistantSelection?>(null) }
        var purpose by rememberSaveable(account.value) { mutableStateOf(AssistantSelection.Primary) }
        var selected by remember(account) { mutableStateOf<io.element.android.libraries.matrix.api.roomlist.RoomSummary?>(null) }

        fun choose(room: RoomId, replacement: Pair<ConfirmedAgent, Set<ConfirmedAgent>>? = null) {
            if (pending) return
            pending = true
            feedback = null
            scope.launch {
                try {
                    val agent = capabilities.identify(AssistantChat(account, room))
                    when {
                        agent == null -> feedback = R.string.screen_assistant_chat_unconfirmed
                        purpose == AssistantSelection.Additional && agent.agentId == null && agents.none { it.chat.hasSameConfirmedAssistantAs(agent.chat) } -> feedback = R.string.assistant_home_no_agent
                        replacement != null && replacement.first != agent -> feedback = R.string.assistant_home_conflict
                        purpose == AssistantSelection.Additional && primary != null && agents.any {
                            it.chat.hasSameConfirmedAssistantAs(primary) && AssistantDirectory.conflicts(it, agent)
                        } -> feedback = R.string.assistant_home_conflict
                        !directory.register(agent, replacement?.second.orEmpty()) -> {
                            val collisions = agents.filter { AssistantDirectory.conflicts(it, agent) }.toSet()
                            if (collisions.isEmpty() || replacement != null) {
                                feedback = R.string.assistant_home_conflict
                            } else {
                                conflict = agent to collisions
                            }
                        }
                        else -> {
                            if (purpose == AssistantSelection.Primary) directory.selectMain(agent)
                            else openChat(room)
                        }
                    }
                } catch (_: IOException) {
                    feedback = R.string.screen_assistant_chat_unconfirmed
                } finally {
                    pending = false
                }
            }
        }
        AssistantHomeList(
            list = list,
            agents = visibleAgents,
            pending = pending,
            feedback = feedback,
            open = { agent ->
                pending = true
                feedback = null
                scope.launch {
                    try {
                        val peer = runCatchingExceptions { client.verifiedAssistantPeer(account, agent.chat.roomId) }.getOrNull()
                        if (peer != null && peer.value == agent.chat.confirmedAssistantUserId) {
                            openChat(agent.chat.roomId)
                        } else {
                            feedback = R.string.screen_assistant_chat_unconfirmed
                        }
                    } finally {
                        pending = false
                    }
                }
            },
            settings = ::settings,
            main = primary,
            select = { mode -> picking = mode },
            ready = navigation != null,
        )
        conflict?.let { proposed ->
            val oldRooms = proposed.second.joinToString { old ->
                rooms.firstOrNull { it.roomId == old.chat.roomId }?.settingsName() ?: old.chat.roomId.value
            }
            val newRoom = candidates.firstOrNull { it.roomId == proposed.first.chat.roomId }?.settingsName() ?: proposed.first.chat.roomId.value
            AlertDialog(
                onDismissRequest = { conflict = null },
                title = { Text(stringResource(R.string.assistant_home_replace_title)) },
                text = { Text(stringResource(R.string.assistant_home_replace_text, oldRooms, newRoom)) },
                confirmButton = {
                    TextButton(text = stringResource(R.string.assistant_use_target), onClick = {
                    conflict = null
                    choose(proposed.first.chat.roomId, replacement = proposed)
                })
                },
                dismissButton = { TextButton(text = stringResource(CommonStrings.action_cancel), onClick = { conflict = null }) },
            )
        }
        if (picking != null || connect) {
            val mode = picking ?: AssistantSelection.Additional
            val close = { picking = null; dismiss() }
            AssistantRoomPicker(
                if (mode == AssistantSelection.Primary) R.string.assistant_primary_setup else R.string.assistant_add_chat,
                candidates,
                null,
                close,
            ) { room ->
                purpose = mode
                selected = room
                close()
            }
        }
        selected?.let { room ->
            AlertDialog(
                onDismissRequest = { selected = null },
                title = { Text(stringResource(if (purpose == AssistantSelection.Primary) R.string.assistant_primary_setup else R.string.assistant_add_chat)) },
                text = { Text(stringResource(
                    if (primary != null && purpose == AssistantSelection.Primary) R.string.assistant_replace_permissions else R.string.assistant_confirm_room,
                    room.settingsName(),
                )) },
                confirmButton = { TextButton(text = stringResource(R.string.assistant_check_apply), onClick = {
                    selected = null
                    choose(room.roomId)
                }) },
                dismissButton = { TextButton(text = stringResource(CommonStrings.action_cancel), onClick = { selected = null }) },
            )
        }
    }
}

internal enum class AssistantSelection { Primary, Additional }

internal data class AgentRow(val agent: ConfirmedAgent, val name: String, val avatarUrl: String? = null)

@Composable
internal fun AssistantHomeList(
    list: LazyListState,
    agents: List<AgentRow>,
    pending: Boolean,
    feedback: Int?,
    open: (ConfirmedAgent) -> Unit,
    settings: (String) -> Unit,
    main: AssistantChat?,
    select: (AssistantSelection) -> Unit,
    ready: Boolean = true,
) {
    var menu by remember { mutableStateOf(false) }
    val primary = agents.firstOrNull { main != null && it.agent.chat.hasSameConfirmedAssistantAs(main) }
    val others = agents.filter { it.agent.chat.roomId != main?.roomId }
    LazyColumn(state = list, contentPadding = PaddingValues(bottom = 104.dp)) {
        if (main == null && ready) {
            item {
                SectionTitle(R.string.assistant_primary_empty)
                Text(stringResource(R.string.assistant_primary_hint), Modifier.padding(horizontal = 16.dp))
                Button(text = stringResource(R.string.assistant_primary_setup),
                    modifier = Modifier.fillMaxWidth().padding(16.dp), enabled = !pending, onClick = { select(AssistantSelection.Primary) })
            }
        }
        if (main != null) {
            item {
                Box {
                    ListItem(
                        leadingContent = primary?.let { ListItemContent.Custom {
                            Avatar(AvatarData(it.agent.chat.roomId.value, it.name, it.avatarUrl, AvatarSize.RoomSelectRoomListItem), AvatarType.User)
                        } },
                        supportingContent = { Text(stringResource(R.string.assistant_primary)) },
                        trailingContent = ListItemContent.Custom {
                            androidx.compose.material3.IconButton(enabled = !pending, onClick = { menu = true }) {
                                androidx.compose.material3.Icon(CompoundIcons.OverflowVertical(), stringResource(R.string.assistant_manage))
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    for (mode in AssistantSelection.entries) {
                                        DropdownMenuItem(text = { Text(stringResource(
                                            if (mode == AssistantSelection.Primary) R.string.assistant_primary_change else R.string.assistant_add_chat
                                        )) }, onClick = { menu = false; select(mode) })
                                    }
                                }
                            }
                        },
                        onClick = { primary?.let { if (!pending) open(it.agent) } },
                    ) { Text(primary?.name ?: stringResource(R.string.screen_assistant_chat_unconfirmed)) }
                }
            }
        }
        if (pending || feedback != null) item {
            Text(stringResource(feedback ?: R.string.screen_assistant_checking_chat), Modifier.padding(16.dp))
        }
        if (primary != null) {
            item { SettingsItem(R.string.screen_assistant_settings_voice, leading = CompoundIcons.MicOn()) { settings("voice") } }
            item { SettingsItem(R.string.assistant_home_phone, leading = CompoundIcons.Mobile()) { settings("tools") } }
            item { SettingsItem(R.string.assistant_home_gateway, leading = CompoundIcons.Computer()) { settings("gateway") } }
        }
        if (others.isNotEmpty()) item { SectionTitle(R.string.assistant_other_chats) }
        items(others, key = { it.agent.chat.roomId.value }) { row ->
            ListItem(
                leadingContent = ListItemContent.Custom {
                    Avatar(AvatarData(row.agent.chat.roomId.value, row.name, row.avatarUrl, AvatarSize.RoomSelectRoomListItem), AvatarType.User)
                },
                enabled = !pending, onClick = { open(row.agent) },
            ) { Text(row.name) }
        }
    }
}

@Composable
private fun SectionTitle(resource: Int) {
    Text(stringResource(resource), Modifier.padding(16.dp), style = ElementTheme.typography.fontHeadingSmMedium)
}

private class AssistantHomePreviewStates : PreviewParameterProvider<List<AgentRow>> {
    private val agents = listOf("Avery", "Lumen").map { name ->
        val chat = AssistantChat(SessionId("@user:example.org"), RoomId("!${name.lowercase()}:example.org"))
        AgentRow(ConfirmedAgent(chat, name.lowercase()), name)
    }
    override val values = sequenceOf(emptyList(), agents.take(1), agents)
}

@PreviewsDayNight
@Composable
private fun AssistantHomePreview(@PreviewParameter(AssistantHomePreviewStates::class) agents: List<AgentRow>) = ElementPreview {
    AssistantHomeList(rememberLazyListState(), agents, pending = false, feedback = null, open = {}, settings = {}, main = agents.firstOrNull()?.agent?.chat, select = {})
}

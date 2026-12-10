// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.features.assistant.impl.AssistantSetupContent
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.libraries.designsystem.components.avatar.Avatar
import io.element.android.libraries.designsystem.components.avatar.AvatarData
import io.element.android.libraries.designsystem.components.avatar.AvatarSize
import io.element.android.libraries.designsystem.components.avatar.AvatarType
import io.element.android.libraries.designsystem.components.list.ListItemContent
import io.element.android.libraries.designsystem.components.button.BackButton
import io.element.android.libraries.designsystem.theme.components.*
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.room.CurrentUserMembership
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.x.R
import kotlinx.coroutines.flow.first
import java.io.IOException

@ContributesBinding(AppScope::class)
class AssistantSetupScreen(
    private val directory: AssistantDirectory,
    private val capabilities: AssistantChatCapability,
) : AssistantSetupContent {
    @Composable
    override fun MainPreference(client: MatrixClient) {
        val account = client.sessionId
        val nav by remember(account) { directory.navigation(account) }.collectAsState(initial = null)
        val rooms by client.roomListService.allRooms.summaries.collectAsState(initial = emptyList())
        val main = nav?.main
        val current = rooms.firstOrNull { it.roomId == main?.roomId }
        val label = current?.settingsName() ?: main?.confirmedAssistantUserId
        var choosing by rememberSaveable(account.value) { mutableStateOf(false) }
        ListItem(
            content = { Text(stringResource(R.string.assistant_primary)) },
            supportingContent = { Text(label ?: stringResource(R.string.assistant_no_main)) },
            leadingContent = current?.let { room -> ListItemContent.Custom {
                Avatar(AvatarData(room.roomId.value, label, room.info.avatarUrl ?: room.info.heroes.firstOrNull()?.avatarUrl,
                    AvatarSize.RoomSelectRoomListItem), AvatarType.User)
            } },
            trailingContent = ListItemContent.Custom { Icon(CompoundIcons.ChevronRight(), contentDescription = null) },
            enabled = nav?.chats?.isNotEmpty() == true,
            onClick = { choosing = true },
        )
        if (choosing) Dialog(onDismissRequest = { choosing = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Selection(client, null, primarySelection = true, close = { choosing = false }, done = { choosing = false })
        }
    }

    @Composable
    override fun Connect(client: MatrixClient, room: RoomId?, close: () -> Unit, open: (RoomId) -> Unit) {
        Selection(client, room, primarySelection = false, close, open)
    }

    @Composable
    private fun Selection(client: MatrixClient, initial: RoomId?, primarySelection: Boolean, close: () -> Unit, done: (RoomId) -> Unit) {
        val account = client.sessionId
        val rooms by client.roomListService.allRooms.summaries.collectAsState(initial = emptyList())
        val nav by remember(account) { directory.navigation(account) }.collectAsState(initial = null)
        val eligible = remember(rooms) {
            rooms.filter { it.info.currentUserMembership == CurrentUserMembership.JOINED && it.info.isDirect &&
                it.info.isEncrypted == true && it.info.joinedMembersCount == 2L }
        }
        var selected by rememberSaveable(account.value, initial?.value) { mutableStateOf(initial?.value) }
        var retry by remember { mutableIntStateOf(0) }
        var error by remember { mutableStateOf<Int?>(null) }
        var replacement by remember { mutableStateOf<Pair<ConfirmedAgent, Set<ConfirmedAgent>>?>(null) }
        var proposed by remember { mutableStateOf<Pair<ConfirmedAgent, Set<ConfirmedAgent>>?>(null) }
        val room = selected?.let(::RoomId)
        val unsupported = rooms.firstOrNull { it.roomId == room }?.info?.let { it.isEncrypted == false || it.joinedMembersCount > 2L } == true
        val ready = room != null && eligible.any { it.roomId == room }
        val finished by rememberUpdatedState(done)
        val title = if (primarySelection) R.string.assistant_primary_change else R.string.assistant_connect_existing
        if (room == null) {
            AssistantRoomPicker(title, eligible.filter { candidate ->
                nav?.let { it.contains(candidate) == primarySelection } == true
            }, primarySelection && nav?.main != null, close, onSelect = { selected = it.roomId.value },
                hint = if (primarySelection) R.string.assistant_primary_hint else R.string.assistant_connect_hint, selectImmediately = !primarySelection)
            return
        }
        LaunchedEffect(account, room, ready, retry) {
            if (!ready) return@LaunchedEffect
            error = null
            try {
                val current = directory.navigation(account).first()
                val known = directory.agents(account).first()
                val agent = capabilities.identify(AssistantChat(account, room))
                val replace = replacement
                val collisions = if (agent == null) emptySet() else known.filter { AssistantDirectory.conflicts(it, agent) }.toSet()
                when {
                    agent == null -> error = R.string.screen_assistant_chat_unconfirmed
                    primarySelection && current.chats[room]?.hasSameConfirmedAssistantAs(agent.chat) != true -> error = R.string.assistant_home_conflict
                    !primarySelection && current.main != null && agent.agentId == null &&
                        known.none { it.chat.hasSameConfirmedAssistantAs(agent.chat) } &&
                        current.main?.hasSameConfirmedAssistantAs(agent.chat) != true -> error = R.string.assistant_home_no_agent
                    replace != null && (replace.first != agent || replace.second != collisions) -> error = R.string.assistant_home_conflict
                    collisions.any { current.main?.hasSameConfirmedAssistantAs(it.chat) == true } -> error = R.string.assistant_home_conflict
                    collisions.isNotEmpty() && replace == null -> proposed = agent to collisions
                    !directory.register(agent, collisions) -> error = R.string.assistant_home_conflict
                    else -> {
                        if (primarySelection || current.main == null) directory.selectMain(agent)
                        finished(room)
                    }
                }
            } catch (_: IOException) {
                error = R.string.screen_assistant_chat_unconfirmed
            }
        }
        Scaffold(topBar = { TopAppBar(titleStr = stringResource(title), navigationIcon = { BackButton(onClick = close) }) }) { padding ->
            Column(Modifier.padding(padding).padding(16.dp)) {
                Text(stringResource(error ?: when {
                    ready -> R.string.screen_assistant_checking_chat
                    unsupported -> R.string.assistant_unsupported_dm
                    else -> R.string.assistant_wait_for_join
                }))
                if (error != null) TextButton(text = stringResource(CommonStrings.action_retry), onClick = { replacement = null; retry++ })
            }
        }
        proposed?.let { conflict ->
            val oldNames = conflict.second.joinToString { old -> rooms.firstOrNull { it.roomId == old.chat.roomId }?.settingsName() ?: old.chat.roomId.value }
            val newName = rooms.firstOrNull { it.roomId == room }?.settingsName() ?: room.value
            AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.assistant_home_replace_title)) },
                text = { Text(stringResource(R.string.assistant_home_replace_text, oldNames, newName)) },
                confirmButton = { TextButton(text = stringResource(R.string.assistant_use_target), onClick = {
                    replacement = conflict
                    proposed = null
                    retry++
                }) }, dismissButton = { TextButton(text = stringResource(CommonStrings.action_cancel), onClick = close) })
        }
    }
}

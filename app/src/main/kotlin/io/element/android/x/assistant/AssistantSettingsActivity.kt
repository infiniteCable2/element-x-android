/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.impl.MapsNavigationListenerBindings
import io.element.android.features.assistant.impl.AssistantConsoleNavigation
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.handleSecureFlag
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.designsystem.components.list.ListItemContent
import io.element.android.libraries.designsystem.components.preferences.DropdownOption
import io.element.android.libraries.designsystem.components.preferences.PreferenceDropdown
import io.element.android.libraries.designsystem.components.preferences.PreferencePage
import io.element.android.libraries.designsystem.components.preferences.PreferenceSwitch
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.IconSource
import io.element.android.libraries.designsystem.theme.components.ListItem
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.designsystem.theme.components.TextButton
import io.element.android.libraries.designsystem.theme.components.TextField
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.room.CurrentUserMembership
import io.element.android.libraries.matrix.api.roomlist.RoomSummary
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions
import io.element.android.libraries.preferences.api.store.AssistantVoiceOptions
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.x.BuildConfig
import io.element.android.x.R
import io.element.android.x.di.AppBindings
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import io.element.android.features.assistant.impl.R as AssistantStrings

class AssistantSettingsActivity : ComponentActivity() {
    companion object {
        const val OPEN_TOOLS = "openTools"
    }

    private val app by lazy { bindings<AppBindings>() }
    private val mapsStatus by lazy { bindings<MapsNavigationListenerBindings>().mapsNavigationStatus() }
    private var mapsAndroidAccess by mutableStateOf(false)
    private var toolboxSettingsRefresh by mutableStateOf(0)
    private var idleDotAccess by mutableStateOf(false)
    private var assistantRole by mutableStateOf(false)
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) setWakeWordEnabled(true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sessionId = intent.getStringExtra("sessionId")?.let { runCatching { SessionId(it) }.getOrNull() }
        if (sessionId == null) {
            finish()
            return
        }
        val lock = app.lockScreenService()
        lock.handleSecureFlag(this)
        lifecycleScope.launch {
            lock.awaitInitialLockCheck()
            if (lock.lockState.value != LockScreenLockState.Unlocked) {
                finish()
                return@launch
            }
            setContent {
                ElementTheme {
                    if (intent.getBooleanExtra("networkSettings", false)) {
                        NetworkSettingsContent(sessionId)
                    } else {
                        SettingsContent(sessionId)
                    }
                }
            }
            lock.lockState.collect { if (it != LockScreenLockState.Unlocked) finish() }
        }
    }

    override fun onResume() {
        super.onResume()
        mapsAndroidAccess = mapsStatus.refreshLocalHistory()
        toolboxSettingsRefresh++
        idleDotAccess = Settings.canDrawOverlays(this)
        assistantRole = app.assistantVoiceController().isActiveAssistant()
    }

    private fun openMapsAndroidAccessSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.screen_assistant_settings_maps_status_android_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAndroidAppPermissions() {
        openAndroidSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun openAndroidLocationSettings() {
        openAndroidSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
    }

    private fun openAndroidSettings(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.screen_assistant_toolbox_location_settings_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setWakeWordEnabled(enabled: Boolean) {
        if (enabled && !AssistantWakeWord.hasPermission(this)) {
            permissions.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        lifecycleScope.launch {
            app.preferencesStore().setAssistantWakeWordEnabled(enabled)
        }
    }

    @Composable
    private fun NetworkSettingsContent(sessionId: SessionId) {
        val scope = rememberCoroutineScope()
        val preferences = app.preferencesStore()
        val selection by remember(preferences) { preferences.getAssistantChatFlow() }.collectAsState(initial = null)
        val selectedNode = selection?.takeIf { it.sessionId == sessionId }
        val rooms = joinedRooms(sessionId)
        val savedRoom = rememberSelectedRoom(sessionId, selection?.sessionId, selection?.roomId, rooms)
        var pick by rememberSaveable { mutableStateOf(false) }
        var proposedNode by remember(sessionId) { mutableStateOf<RoomSummary?>(null) }
        AssistantNetworkSettings(
            app = app,
            chat = selectedNode,
            chatLabel = roomLabel(selection?.roomId, savedRoom),
            refresh = toolboxSettingsRefresh,
            openAndroidAppPermissions = ::openAndroidAppPermissions,
            openAndroidLocationSettings = ::openAndroidLocationSettings,
            onBack = ::finish,
            selectNodeRoom = { pick = true },
        )
        if (pick) {
            AssistantRoomPicker(
                pickerTitle = R.string.screen_network_settings_choose_node_chat,
                rooms = rooms.filter { it.info.isDirect && it.info.isEncrypted == true && it.info.joinedMembersCount == 2L },
                selectedRoom = savedRoom,
                onDismiss = { pick = false },
            ) { selected ->
                pick = false
                proposedNode = selected
            }
        }
        proposedNode?.let { room ->
            NodeTargetConfirmation(room.settingsName(), dismiss = { proposedNode = null }) {
                proposedNode = null
                scope.launch { preferences.setAssistantChatEnabled(AssistantChat(sessionId, room.roomId), true) }
            }
        }
    }

    @Composable
    private fun joinedRooms(sessionId: SessionId): List<RoomSummary> = key(sessionId) {
        val summaries by produceState(emptyList<RoomSummary>()) {
            app.matrixClientProvider().getOrRestore(sessionId).getOrNull()?.roomListService?.allRooms?.summaries?.collect {
                value = it.filter { room -> !room.info.isSpace && room.info.currentUserMembership == CurrentUserMembership.JOINED }
            }
        }
        summaries
    }

    @Composable
    private fun SettingsContent(sessionId: SessionId) {
        val scope = rememberCoroutineScope()
        val prefs = app.preferencesStore()
        val controller = app.assistantVoiceController()
        val activeAttempt by controller.activeAttempt.collectAsState()
        val voiceSelection by remember { prefs.getAndroidAssistantChatFlow() }.collectAsState(initial = null)
        val selectedAssistant = voiceSelection?.takeIf { it.sessionId == sessionId }
        val selectedNode by remember { prefs.getAssistantChatFlow() }.collectAsState(initial = null)
        val selectedOperator by remember(sessionId) { app.assistantDirectory().operator(sessionId) }.collectAsState(initial = null)
        var confirmingChat by remember { mutableStateOf(false) }
        var confirmationFailed by remember { mutableStateOf(false) }
        fun confirmChat(target: AssistantChat, operator: Boolean = false) {
            if (confirmingChat) return
            confirmingChat = true
            confirmationFailed = false
            scope.launch {
                try {
                    val agent = app.assistantChatCapability().identify(target)
                    if (agent != null && app.assistantDirectory().register(agent)) {
                        if (operator) {
                            app.assistantDirectory().selectOperator(agent.chat, replace = true)
                        } else {
                            prefs.getAndroidAssistantChatFlow().first()?.let { app.assistantDirectory().selectOperator(it, replace = false) }
                            prefs.setAndroidAssistantChat(agent.chat)
                        }
                    } else {
                        confirmationFailed = true
                    }
                } catch (_: java.io.IOException) {
                    confirmationFailed = true
                } finally {
                    confirmingChat = false
                }
            }
        }
        val wakeWordEnabled by remember { prefs.getAssistantWakeWordEnabledFlow() }.collectAsState(initial = false)
        val wakeStatus by AssistantWakeWord.status.collectAsState()
        val transparency by remember { prefs.getAssistantOverlayTransparencyFlow() }.collectAsState(initial = 0)
        val voiceOptions by remember { prefs.getAssistantVoiceOptionsFlow() }.collectAsState(initial = AssistantVoiceOptions())
        val voiceAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val wakeAvailable = voiceAvailable && BuildConfig.HAS_ASSISTANT_WAKE_WORD
        val summaries = joinedRooms(sessionId)
        val savedAssistantRoom = rememberSelectedRoom(sessionId, selectedAssistant?.sessionId, selectedAssistant?.roomId, summaries)
        val initialPage = when {
            intent.getBooleanExtra(OPEN_TOOLS, false) -> AssistantSettingsPage.Tools
            intent.getStringExtra("page") == "voice" -> AssistantSettingsPage.Voice
            intent.getStringExtra("page") == "gateway" -> AssistantSettingsPage.Gateway
            else -> AssistantSettingsPage.Main
        }
        var page by rememberSaveable { mutableStateOf(initialPage) }
        var toolboxPage by key(sessionId, "toolboxPages") {
            rememberSaveable { mutableStateOf<AssistantToolboxPage>(AssistantToolboxPage.Root) }
        }
        val saveablePages = rememberSaveableStateHolder()
        var picker by rememberSaveable { mutableStateOf<AssistantSettingsPage?>(null) }
        val goBack = {
            when {
                page == initialPage && (page != AssistantSettingsPage.Tools || toolboxPage == AssistantToolboxPage.Root) -> finish()
                page == AssistantSettingsPage.Appearance -> page = AssistantSettingsPage.Dot
                page == AssistantSettingsPage.Dot -> page = AssistantSettingsPage.Voice
                page == AssistantSettingsPage.Tools -> {
                    val parent = toolboxPage.parent()
                    if (parent == null) page = AssistantSettingsPage.Main else toolboxPage = parent
                }
                else -> page = AssistantSettingsPage.Main
            }
        }
        BackHandler(page != AssistantSettingsPage.Main, onBack = goBack)
        val currentAssistantInfo = selectedAssistant?.takeIf { it.sessionId == sessionId }
            ?.let { selection -> summaries.firstOrNull { it.roomId == selection.roomId } }?.info
        val canUseVoice = currentAssistantInfo?.let { it.isDirect && it.isEncrypted == true && it.joinedMembersCount == 2L } == true &&
            selectedAssistant?.confirmedAssistantDeviceId != null
        val title = if (page != AssistantSettingsPage.Tools) {
            stringResource(page.title)
        } else {
            when (val current = toolboxPage) {
            AssistantToolboxPage.Root -> stringResource(toolboxCategoryTitle(null))
            is AssistantToolboxPage.Category -> stringResource(toolboxCategoryTitle(current.id))
            is AssistantToolboxPage.App -> current.label
            AssistantToolboxPage.MapsHistory -> stringResource(R.string.screen_assistant_settings_maps_history)
        }
        }
        val pageKey = if (page == AssistantSettingsPage.Tools) toolboxPage else page.name
        saveablePages.SaveableStateProvider(pageKey) {
            PreferencePage(title, onBackClick = goBack) {
                when (page) {
                    AssistantSettingsPage.Main -> {
                        activeAttempt?.let { attempt ->
                            SettingsItem(R.string.screen_assistant_voice_reopen) {
                                if (controller.canReopen(attempt)) AssistantVoiceService.reopen(attempt)
                            }
                        }
                        AssistantSettingsMenu { page = it }
                        SettingsItem(R.string.assistant_home_gateway) { page = AssistantSettingsPage.Gateway }
                        SettingsItem(R.string.assistant_home_inbox) {
                            AssistantConsoleNavigation.open(this@AssistantSettingsActivity, sessionId)
                        }
                    }
                    AssistantSettingsPage.Gateway -> {
                        val gateway = selectedOperator ?: selectedAssistant?.takeIf { it.sessionId == sessionId && it.confirmedAssistantDeviceId != null }
                        SettingsItem(R.string.assistant_gateway_target, roomLabel(gateway?.roomId,
                            rememberSelectedRoom(sessionId, gateway?.sessionId, gateway?.roomId, summaries))) { picker = page }
                        SettingsItem(AssistantStrings.string.screen_assistant_devices, enabled = gateway != null) {
                            AssistantConsoleNavigation.open(this@AssistantSettingsActivity, sessionId, devices = true)
                        }
                        SettingsItem(R.string.assistant_home_inbox, enabled = gateway != null) {
                            AssistantConsoleNavigation.open(this@AssistantSettingsActivity, sessionId)
                        }
                        if (confirmingChat) Text(stringResource(R.string.screen_assistant_checking_chat))
                        if (confirmationFailed) Text(stringResource(R.string.screen_assistant_chat_unconfirmed))
                    }
                    AssistantSettingsPage.Dot -> {
                        PreferenceSwitch(
                            title = stringResource(R.string.screen_assistant_dot_idle),
                            subtitle = stringResource(R.string.assistant_dot_visibility),
                            isChecked = voiceOptions.overlay.showIdleDot,
                            onCheckedChange = { enabled -> scope.launch { prefs.updateAssistantOverlayOptions { it.copy(showIdleDot = enabled) } } },
                        )
                        if (voiceOptions.overlay.showIdleDot && !assistantRole) {
                            SettingsItem(R.string.screen_assistant_settings_system) {
                                openAndroidSettings(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                            }
                        }
                        if (voiceOptions.overlay.showIdleDot && !idleDotAccess) {
                            SettingsItem(R.string.screen_assistant_dot_android_permission) {
                                openAndroidSettings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", packageName, null)))
                            }
                        }
                        SettingsItem(R.string.assistant_dot_target, roomLabel(selectedAssistant?.roomId, savedAssistantRoom), !confirmingChat) { picker = page }
                        if (confirmingChat) Text(stringResource(R.string.screen_assistant_checking_chat))
                        if (confirmationFailed) Text(stringResource(R.string.screen_assistant_chat_unconfirmed))
                        Text(stringResource(R.string.assistant_dot_between))
                        DotGestureSetting(R.string.assistant_dot_tap, voiceOptions.overlay.tap) { action ->
                            scope.launch { prefs.updateAssistantOverlayOptions { it.copy(tap = action) } }
                        }
                        DotGestureSetting(R.string.assistant_dot_hold, voiceOptions.overlay.hold) { action ->
                            scope.launch { prefs.updateAssistantOverlayOptions { it.copy(hold = action) } }
                        }
                        SettingsItem(AssistantSettingsPage.Appearance.title) { page = AssistantSettingsPage.Appearance }
                    }
                    AssistantSettingsPage.Voice -> {
                        val chat = selectedAssistant?.takeIf { it.sessionId == sessionId }
                        if (voiceAvailable) {
                            val status = when {
                                !voiceOptions.overlay.showIdleDot -> R.string.assistant_dot_calls_only
                                !assistantRole -> R.string.assistant_dot_role_needed
                                !idleDotAccess -> R.string.screen_assistant_dot_android_permission
                                !canUseVoice -> R.string.assistant_dot_choose_target
                                else -> R.string.assistant_dot_enabled
                            }
                            SettingsItem(AssistantSettingsPage.Dot.title, stringResource(status)) { page = AssistantSettingsPage.Dot }
                        }
                        SettingsItem(
                            R.string.screen_assistant_settings_choose_chat,
                            roomLabel(chat?.roomId, savedAssistantRoom),
                            enabled = !confirmingChat,
                        ) { picker = page }
                        if (confirmingChat) Text(stringResource(R.string.screen_assistant_checking_chat))
                        if (confirmationFailed) Text(stringResource(R.string.screen_assistant_chat_unconfirmed))
                        if (chat?.sessionId == sessionId && chat.confirmedAssistantDeviceId == null) {
                            SettingsItem(R.string.screen_assistant_confirm_chat, enabled = !confirmingChat) { confirmChat(chat) }
                        }
                        if (chat != null) {
                            SettingsItem(R.string.screen_assistant_settings_clear, enabled = !confirmingChat) {
                                scope.launch {
                                    app.assistantDirectory().selectOperator(chat, replace = false)
                                    prefs.setAndroidAssistantChat(null)
                                }
                        }
                        }
                        if (chat?.sessionId == sessionId && chat.confirmedAssistantDeviceId != null) {
                            SettingsItem(AssistantStrings.string.screen_assistant_devices) {
                                AssistantConsoleNavigation.open(this@AssistantSettingsActivity, sessionId, devices = true)
                            }
                        }
                        SettingsItem(R.string.screen_assistant_settings_system) { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
                        if (voiceAvailable && chat?.sessionId == sessionId) {
                            PreferenceSwitch(
                                title = stringResource(R.string.screen_assistant_settings_direct_voice),
                                subtitle = if (canUseVoice) null else stringResource(R.string.screen_assistant_voice_direct),
                                isChecked = chat.voiceEnabled,
                                enabled = canUseVoice,
                                onCheckedChange = { scope.launch { prefs.setAndroidAssistantDirectVoice(chat, it) } },
                            )
                        }
                        if (wakeAvailable) {
                            PreferenceSwitch(
                                title = stringResource(R.string.screen_assistant_wake_word_title),
                                subtitle = stringResource(wakeStatus.settingsLabel(wakeWordEnabled)),
                                isChecked = wakeWordEnabled,
                                onCheckedChange = ::setWakeWordEnabled,
                            )
                            if (chat != null && chat.sessionId == sessionId && canUseVoice && chat.voiceEnabled && wakeWordEnabled) {
                                PreferenceSwitch(
                                    title = stringResource(R.string.screen_assistant_wake_word_lock_screen),
                                    subtitle = stringResource(R.string.screen_assistant_wake_word_lock_screen_description),
                                    isChecked = chat.wakeWordWhileLocked,
                                    onCheckedChange = { scope.launch { prefs.setAndroidAssistantWakeWhileLocked(chat, it) } },
                                )
                            }
                        }
                        SpeechTimeoutSetting(voiceOptions.speechTimeoutSeconds) { scope.launch { prefs.setAssistantSpeechTimeout(it) } }
                    }
                    AssistantSettingsPage.Tools -> {
                        val chat = selectedNode?.takeIf { it.sessionId == sessionId }
                        if (toolboxPage == AssistantToolboxPage.Root) {
                            SettingsItem(R.string.screen_network_settings_choose_node_chat, roomLabel(chat?.roomId,
                                rememberSelectedRoom(sessionId, chat?.sessionId, chat?.roomId, summaries))) { picker = page }
                            if (chat != null) {
                                PreferenceSwitch(
                                    title = stringResource(R.string.screen_network_settings_switch),
                                    subtitle = stringResource(R.string.screen_network_settings_switch_description),
                                    isChecked = chat.networkNodeEnabled,
                                    onCheckedChange = { enabled -> scope.launch { prefs.setAssistantNetworkNodeEnabled(chat, enabled) } },
                                )
                                NodeConnection(app, chat)
                            }
                            SettingsItem(R.string.screen_network_settings_title) {
                                startActivity(Intent(this@AssistantSettingsActivity, AssistantSettingsActivity::class.java)
                                    .putExtra("sessionId", sessionId.value).putExtra("networkSettings", true))
                            }
                        }
                        if (chat == null) {
                            Text(stringResource(R.string.screen_assistant_settings_tools_require_chat))
                        } else {
                            val current = toolboxPage
                            val category = when (current) {
                                is AssistantToolboxPage.Category -> current.id
                                is AssistantToolboxPage.App -> current.category
                                AssistantToolboxPage.MapsHistory -> AndroidToolCapabilities.MAPS
                                AssistantToolboxPage.Root -> null
                            }
                            if (category == null) {
                                PreferenceSwitch(
                                    title = stringResource(R.string.screen_assistant_toolbox_enabled),
                                    subtitle = stringResource(R.string.screen_assistant_toolbox_enabled_description),
                                    isChecked = chat.toolboxEnabled,
                                    onCheckedChange = { enabled -> scope.launch { prefs.setAssistantToolboxEnabled(chat, enabled) } },
                                )
                            }
                            if (!chat.toolboxEnabled) return@PreferencePage
                            if (current == AssistantToolboxPage.MapsHistory) {
                                MapsHistorySettings(chat, scope)
                                return@PreferencePage
                            }
                            AssistantToolboxSettings(
                                app,
                                chat,
                                toolboxSettingsRefresh,
                                scope = scope,
                                category = category,
                                appPackage = (current as? AssistantToolboxPage.App)?.packageName,
                                onOpenCategory = { toolboxPage = AssistantToolboxPage.Category(it) },
                                onOpenApp = { packageName, label ->
                                    if (category != null) toolboxPage = AssistantToolboxPage.App(category, packageName, label)
                                },
                                openAndroidNotificationAccess = ::openMapsAndroidAccessSettings,
                                openAndroidAppPermissions = ::openAndroidAppPermissions,
                            )
                            if (current == AssistantToolboxPage.Category(AndroidToolCapabilities.MAPS)) {
                                val mapsEnabled = AndroidToolCapabilities.mapsEnabled(chat.toolCapabilities)
                                if (mapsEnabled && AndroidToolCapabilities.MAPS_NAVIGATION_STATUS in chat.toolCapabilities) {
                                    MapsNotificationAccessSetting()
                                }
                                SettingsItem(R.string.screen_assistant_settings_maps_history, enabled = mapsEnabled) {
                                    toolboxPage = AssistantToolboxPage.MapsHistory
                                }
                            }
                        }
                    }
                    AssistantSettingsPage.Appearance -> {
                        AssistantPointPreview(voiceOptions, transparency, savedAssistantRoom?.label)
                        TransparencySetting(transparency) { scope.launch { prefs.setAssistantOverlayTransparency(it) } }
                        FontSizeSetting(voiceOptions.fontPercent) { scope.launch { prefs.setAssistantOverlayFontSize(it) } }
                        DotSettings(voiceOptions.overlay) { change -> scope.launch { prefs.updateAssistantOverlayOptions(change) } }
                    }
                }
            }
        }
        var candidate by remember(sessionId) { mutableStateOf<Pair<AssistantSettingsPage, RoomSummary>?>(null) }
        candidate?.let { (destination, room) ->
            if (destination == AssistantSettingsPage.Tools) {
                NodeTargetConfirmation(room.settingsName(), dismiss = { candidate = null }) {
                    candidate = null
                    scope.launch { prefs.setAssistantChatEnabled(AssistantChat(sessionId, room.roomId), true) }
                }
            } else AlertDialog(
                onDismissRequest = { candidate = null },
                title = { Text(stringResource(if (destination == AssistantSettingsPage.Gateway) R.string.assistant_gateway_target else R.string.assistant_dot_target)) },
                text = { Text(stringResource(if (destination == AssistantSettingsPage.Gateway) R.string.assistant_gateway_confirm else R.string.assistant_voice_confirm, room.settingsName())) },
                confirmButton = { TextButton(text = stringResource(R.string.assistant_use_target), onClick = {
                    candidate = null
                    confirmChat(AssistantChat(sessionId, room.roomId), operator = destination == AssistantSettingsPage.Gateway)
                }) },
                dismissButton = { TextButton(text = stringResource(CommonStrings.action_cancel), onClick = { candidate = null }) },
            )
        }
        val target = picker
        if (target != null) {
            AssistantRoomPicker(
                when (target) {
                    AssistantSettingsPage.Gateway -> R.string.assistant_gateway_target
                    AssistantSettingsPage.Tools -> R.string.screen_network_settings_choose_node_chat
                    else -> R.string.assistant_dot_target
                },
                summaries.filter { it.info.isDirect && it.info.isEncrypted == true && it.info.joinedMembersCount == 2L },
                if (target == AssistantSettingsPage.Gateway && selectedOperator != null) {
                    rememberSelectedRoom(sessionId, selectedOperator?.sessionId, selectedOperator?.roomId, summaries)
                } else if (target == AssistantSettingsPage.Tools) {
                    rememberSelectedRoom(sessionId, selectedNode?.sessionId, selectedNode?.roomId, summaries)
                } else savedAssistantRoom,
                { picker = null },
            ) { room ->
                picker = null
                candidate = target to room
            }
        }
    }

    @Composable
    private fun DotSettings(
        options: AssistantOverlayOptions,
        update: ((AssistantOverlayOptions) -> AssistantOverlayOptions) -> Unit,
    ) {
        PreferenceSwitch(
            title = stringResource(R.string.screen_assistant_dot_start_controls),
            isChecked = options.openControlsOnStart,
            onCheckedChange = { checked -> update { it.copy(openControlsOnStart = checked) } },
        )
        PreferenceDropdown(
            title = stringResource(R.string.screen_assistant_dot_text_on_start),
            selectedOption = AssistantTextOnStartOption.entries.first { it.value == options.textOnStart },
            options = AssistantTextOnStartOption.entries.toImmutableList(),
            onSelectOption = { option -> update { it.copy(textOnStart = option.value) } },
        )
        PreferenceSwitch(
            title = stringResource(R.string.screen_assistant_dot_vertical),
            isChecked = options.orientation == AssistantOverlayOptions.Orientation.Vertical,
            onCheckedChange = { checked ->
                val orientation = if (checked) AssistantOverlayOptions.Orientation.Vertical else AssistantOverlayOptions.Orientation.Horizontal
                update { it.copy(orientation = orientation) }
            },
        )
    }

    @Composable
    private fun MapsHistorySettings(chat: AssistantChat, settingsScope: CoroutineScope) {
        val mapsEnabled = AndroidToolCapabilities.mapsEnabled(chat.toolCapabilities)
        val historyEnabled = mapsEnabled && chat.mapsNavigationHistoryEnabled
        var showEntries by remember(chat.sessionId, chat.roomId, historyEnabled, mapsAndroidAccess) { mutableStateOf(false) }
        PreferenceSwitch(
            title = stringResource(R.string.screen_assistant_settings_maps_history),
            subtitle = stringResource(R.string.screen_assistant_settings_maps_history_description),
            isChecked = historyEnabled,
            enabled = mapsEnabled,
            onCheckedChange = { enabled -> settingsScope.launch { app.preferencesStore().setAssistantMapsNavigationHistoryEnabled(chat, enabled) } },
        )
        if (historyEnabled) {
            MapsNotificationAccessSetting()
            SettingsItem(R.string.screen_assistant_settings_maps_history_open, enabled = mapsAndroidAccess) {
                mapsAndroidAccess = mapsStatus.refreshLocalHistory()
                showEntries = mapsAndroidAccess
            }
            if (showEntries && mapsAndroidAccess) {
                val entries by mapsStatus.navigationHistory.collectAsState()
                MapsNavigationHistoryDialog(entries) { showEntries = false }
            }
        }
    }

    @Composable
    private fun MapsNotificationAccessSetting() {
        SettingsItem(
            title = R.string.screen_assistant_settings_maps_status_android,
            description = stringResource(
                if (mapsAndroidAccess) {
                    R.string.screen_assistant_settings_maps_status_android_on
                } else {
                    R.string.screen_assistant_settings_maps_status_android_off
                },
            ),
            onClick = ::openMapsAndroidAccessSettings,
        )
    }
}

@StringRes
internal fun AssistantOverlayOptions.Action.label() = when (this) {
    AssistantOverlayOptions.Action.Conversation -> R.string.assistant_dot_conversation
    AssistantOverlayOptions.Action.Chat -> R.string.assistant_dot_chat
    AssistantOverlayOptions.Action.None -> R.string.assistant_dot_none
}

@Composable
private fun DotGestureSetting(@StringRes title: Int, action: AssistantOverlayOptions.Action, onSelect: (AssistantOverlayOptions.Action) -> Unit) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    SettingsItem(title, stringResource(action.label())) { choosing = true }
    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text(stringResource(title)) },
        text = {
            Column {
                AssistantOverlayOptions.Action.entries.forEach { option ->
                    ListItem(
                        modifier = Modifier.semantics { selected = option == action },
                        trailingContent = if (option == action) ListItemContent.Icon(IconSource.Vector(CompoundIcons.Check())) else null,
                        onClick = { choosing = false; onSelect(option) },
                    ) { Text(stringResource(option.label())) }
                }
            }
        },
        confirmButton = { TextButton(text = stringResource(CommonStrings.action_cancel), onClick = { choosing = false }) },
    )
}

private enum class AssistantTextOnStartOption(
    val value: AssistantOverlayOptions.TextOnStart,
    @StringRes private val title: Int,
) : DropdownOption {
    Off(AssistantOverlayOptions.TextOnStart.Off, R.string.screen_assistant_dot_text_off),
    WithControls(AssistantOverlayOptions.TextOnStart.WithControls, R.string.screen_assistant_dot_text_with_controls),
    AlongsideDot(AssistantOverlayOptions.TextOnStart.AlongsideDot, R.string.screen_assistant_dot_text_alongside);

    @Composable
    override fun getText(): String = stringResource(title)
}

private enum class AssistantSettingsPage(@StringRes val title: Int) {
    Main(R.string.screen_assistant_settings_title),
    Dot(R.string.assistant_dot_title),
    Gateway(R.string.assistant_home_gateway),
    Voice(R.string.screen_assistant_settings_voice),
    Tools(R.string.screen_assistant_settings_tools),
    Appearance(R.string.screen_assistant_settings_appearance),
}

@Composable
private fun AssistantSettingsMenu( onOpen: (AssistantSettingsPage) -> Unit) {
    SettingsItem(AssistantSettingsPage.Voice.title) { onOpen(AssistantSettingsPage.Voice) }
    SettingsItem(AssistantSettingsPage.Tools.title) { onOpen(AssistantSettingsPage.Tools) }
}

@Composable
internal fun SettingsItem(
    @StringRes title: Int,
    description: String? = null,
    enabled: Boolean = true,
    leading: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit,
) {
    ListItem(
        content = { Text(stringResource(title)) },
        leadingContent = leading?.let { ListItemContent.Icon(IconSource.Vector(it)) },
        trailingContent = ListItemContent.Icon(IconSource.Vector(CompoundIcons.ChevronRight())),
        supportingContent = if (description == null) {
            null
        } else {
            { Text(description) }
        },
        enabled = enabled,
        onClick = onClick,
    )
}

@Composable
private fun rememberSelectedRoom(account: SessionId, owner: SessionId?, roomId: RoomId?, rooms: List<RoomSummary>): AssistantSettingsRoom? {
    var previous by remember { mutableStateOf<AssistantSettingsRoom?>(null) }
    val selection = resolveAssistantSettingsRoom(account, owner, roomId, rooms, previous)
    SideEffect { previous = selection }
    return selection
}

@Composable
private fun roomLabel(roomId: RoomId?, selection: AssistantSettingsRoom?): String = when {
    roomId == null -> stringResource(R.string.screen_assistant_settings_no_chat)
    selection == null -> stringResource(R.string.screen_assistant_settings_other_account)
    else -> selection.label
}

@StringRes
private fun AssistantWakeWord.Status.settingsLabel(enabled: Boolean): Int {
    if (!enabled) return R.string.screen_assistant_wake_word_description
    return when (this) {
        AssistantWakeWord.Status.Off -> R.string.screen_assistant_wake_word_waiting
        AssistantWakeWord.Status.Starting -> R.string.screen_assistant_wake_word_starting
        AssistantWakeWord.Status.Listening -> R.string.screen_assistant_wake_word_listening
        AssistantWakeWord.Status.Detected -> R.string.screen_assistant_wake_word_detected
        AssistantWakeWord.Status.Paused -> R.string.screen_assistant_wake_word_paused
        AssistantWakeWord.Status.Unavailable -> R.string.screen_assistant_wake_word_unavailable
        AssistantWakeWord.Status.Failed -> R.string.screen_assistant_wake_word_failed
    }
}

@Composable
private fun TransparencySetting(transparency: Int, save: (Int) -> Unit) {
    var slider by remember(transparency) { mutableStateOf(transparency) }
    Text(stringResource(R.string.screen_assistant_settings_transparency, slider))
    Slider(value = slider.toFloat(), onValueChange = { slider = it.roundToInt() }, valueRange = 0f..60f, onValueChangeFinished = { save(slider) })
    Text(stringResource(R.string.screen_assistant_settings_transparency_description))
}

@Composable
private fun FontSizeSetting(percent: Int, save: (Int) -> Unit) {
    var slider by remember(percent) { mutableStateOf(percent) }
    val range = AssistantVoiceOptions.fontSizes
    Text(stringResource(R.string.screen_assistant_settings_font_size, slider))
    Slider(
        value = slider.toFloat(),
        onValueChange = { slider = it.roundToInt() },
        valueRange = range.first.toFloat()..range.last.toFloat(),
        steps = 4,
        onValueChangeFinished = { save(slider) },
    )
}

@Composable
private fun SpeechTimeoutSetting(seconds: Int, save: (Int) -> Unit) {
    val durations = AssistantVoiceOptions.speechTimeouts
    var position by remember(seconds) { mutableStateOf(durations.indexOf(seconds).coerceAtLeast(0)) }
    val chosen = durations[position]
    Text(
        if (chosen == 0) {
            stringResource(R.string.screen_assistant_settings_speech_timeout_off)
        } else {
            stringResource(R.string.screen_assistant_settings_speech_timeout, chosen)
        }
    )
    Slider(
        value = position.toFloat(),
        onValueChange = { position = it.roundToInt() },
        valueRange = 0f..durations.lastIndex.toFloat(),
        steps = durations.size - 2,
        onValueChangeFinished = { save(durations[position]) },
    )
    Text(stringResource(R.string.screen_assistant_settings_speech_timeout_description))
}

@Composable
private fun NodeTargetConfirmation(room: String, dismiss: () -> Unit, apply: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.screen_network_settings_choose_node_chat)) },
        text = { Text(stringResource(R.string.assistant_node_confirm, room)) },
        confirmButton = { TextButton(text = stringResource(R.string.assistant_use_target), onClick = apply) },
        dismissButton = { TextButton(text = stringResource(CommonStrings.action_cancel), onClick = dismiss) },
    )
}

@Composable
internal fun AssistantRoomPicker(
    @StringRes pickerTitle: Int,
    rooms: List<RoomSummary>,
    selectedRoom: AssistantSettingsRoom?,
    onDismiss: () -> Unit,
    onSelect: (RoomSummary) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(rooms, query) { rooms.filter { it.settingsName().contains(query.trim(), ignoreCase = true) } }
    val missing = selectedRoom?.takeIf { room ->
        rooms.none { it.roomId == room.roomId } && room.label.contains(query.trim(), ignoreCase = true)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(pickerTitle))
        },
        text = {
            Column {
                TextField(value = query, onValueChange = { query = it }, label = stringResource(CommonStrings.action_search), singleLine = true)
                if (filtered.isEmpty() && missing == null) Text(stringResource(R.string.screen_assistant_settings_no_matches))
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    if (missing != null) {
                        item(key = missing.roomId.value) {
                            ListItem(
                                modifier = Modifier.semantics { selected = true },
                                supportingContent = { Text(stringResource(R.string.screen_assistant_settings_selected_chat_missing)) },
                                trailingContent = ListItemContent.Icon(IconSource.Vector(CompoundIcons.Check())),
                                enabled = false,
                            ) { Text(missing.label) }
                        }
                    }
                    items(items = filtered, key = { it.roomId.value }) { room ->
                        val isSelected = room.roomId == selectedRoom?.roomId
                        ListItem(
                            modifier = Modifier.semantics { selected = isSelected },
                            trailingContent = if (isSelected) ListItemContent.Icon(IconSource.Vector(CompoundIcons.Check())) else null,
                            onClick = { onSelect(room) },
                        ) {
                            Text(room.settingsName())
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(text = stringResource(CommonStrings.action_cancel), onClick = onDismiss) },
    )
}

@PreviewsDayNight
@Composable
private fun AssistantSettingsPreview() = ElementPreview {
    PreferencePage(stringResource(R.string.screen_assistant_settings_title), onBackClick = {}) {
        AssistantSettingsMenu(onOpen = {})
    }
}

@PreviewsDayNight
@Composable
private fun AssistantVoiceOptionsPreview() = ElementPreview {
    Column {
        FontSizeSetting(100, save = {})
        SpeechTimeoutSetting(6, save = {})
    }
}

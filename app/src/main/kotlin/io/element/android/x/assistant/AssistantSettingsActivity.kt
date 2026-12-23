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
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Column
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
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.handleSecureFlag
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.designsystem.components.avatar.Avatar
import io.element.android.libraries.designsystem.components.avatar.AvatarData
import io.element.android.libraries.designsystem.components.avatar.AvatarSize
import io.element.android.libraries.designsystem.components.avatar.AvatarType
import io.element.android.libraries.designsystem.components.list.ListItemContent
import io.element.android.libraries.designsystem.components.preferences.PreferencePage
import io.element.android.libraries.designsystem.components.preferences.PreferenceSwitch
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.IconSource
import io.element.android.libraries.designsystem.theme.components.ListItem
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.designsystem.theme.components.Button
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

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
                    if (intent.getStringExtra("page") == "overview") {
                        AssistantPreferences(sessionId, ::finish)
                    } else if (intent.getBooleanExtra("networkSettings", false)) {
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
        val preferences = app.preferencesStore()
        val selection by remember { preferences.getAssistantChatFlow() }.collectAsState(initial = null)
        val navigation by remember(sessionId) { app.assistantDirectory().navigation(sessionId) }.collectAsState(initial = null)
        val main = navigation?.main
        val binding by remember(main) {
            main?.let { app.assistantNodeCoordinator().observeSavedBinding(it.sessionId, it.roomId) } ?: kotlinx.coroutines.flow.flowOf(null)
        }.collectAsState(initial = null)
        val chat = selection?.takeIf { main != null && it.hasSameTargetAs(main) && binding?.matchesMain(main) == true }
        AssistantNetworkSettings(
            app = app,
            chat = chat,
            refresh = toolboxSettingsRefresh,
            openAndroidAppPermissions = ::openAndroidAppPermissions,
            openAndroidLocationSettings = ::openAndroidLocationSettings,
            onBack = ::finish,
        )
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
    internal fun SettingsContent(sessionId: SessionId) {
        val scope = rememberCoroutineScope()
        val prefs = app.preferencesStore()
        val controller = app.assistantVoiceController()
        val activeAttempt by controller.activeAttempt.collectAsState()
        val voiceSelection by remember { prefs.getAndroidAssistantChatFlow() }.collectAsState(initial = null)
        val nav by remember(sessionId) { app.assistantDirectory().navigation(sessionId) }.collectAsState(initial = null)
        val main = nav?.main
        val selectedAssistant = main?.let { primary -> voiceSelection?.takeIf { it.hasSameConfirmedAssistantAs(primary) } ?: primary }
        val binding by remember(main) {
            main?.let { app.assistantNodeCoordinator().observeSavedBinding(it.sessionId, it.roomId) } ?: kotlinx.coroutines.flow.flowOf(null)
        }.collectAsState(initial = null)
        val paired = binding?.matchesMain(main) == true
        val selectedNode by remember { prefs.getAssistantChatFlow() }.collectAsState(initial = null)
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
            intent.getStringExtra("page") == "apps" -> AssistantSettingsPage.Apps
            else -> AssistantSettingsPage.Voice
        }
        var page by rememberSaveable { mutableStateOf(initialPage) }
        var toolboxPage by key(sessionId, "toolboxPages") {
            rememberSaveable { mutableStateOf<AssistantToolboxPage>(AssistantToolboxPage.Root) }
        }
        val saveablePages = rememberSaveableStateHolder()
        var pairPhone by rememberSaveable(sessionId.value, main?.roomId?.value, main?.confirmedAssistantDeviceId) { mutableStateOf(false) }
        val goBack = {
            when {
                page == initialPage && (page != AssistantSettingsPage.Apps || toolboxPage == AssistantToolboxPage.Root) -> finish()
                page == AssistantSettingsPage.Appearance -> page = AssistantSettingsPage.Dot
                page == AssistantSettingsPage.Dot -> page = AssistantSettingsPage.Voice
                page == AssistantSettingsPage.Apps -> {
                    val parent = toolboxPage.parent()
                    if (parent == null) page = AssistantSettingsPage.Tools else toolboxPage = parent
                }
                else -> finish()
            }
        }
        BackHandler(onBack = goBack)
        val currentAssistantInfo = selectedAssistant?.takeIf { it.sessionId == sessionId }
            ?.let { selection -> summaries.firstOrNull { it.roomId == selection.roomId } }?.info
        val canUseVoice = currentAssistantInfo?.let { it.isDirect && it.isEncrypted == true && it.joinedMembersCount == 2L } == true &&
            selectedAssistant?.confirmedAssistantDeviceId != null
        val title = if (page != AssistantSettingsPage.Apps) {
            stringResource(page.title)
        } else {
            when (val current = toolboxPage) {
                AssistantToolboxPage.Root -> stringResource(page.title)
                is AssistantToolboxPage.Category -> stringResource(toolboxCategoryTitle(current.id))
                is AssistantToolboxPage.App -> current.label
                AssistantToolboxPage.MapsHistory -> stringResource(R.string.screen_assistant_settings_maps_history)
            }
        }
        val pageKey = if (page == AssistantSettingsPage.Apps) toolboxPage else page.name
        saveablePages.SaveableStateProvider(pageKey) {
            PreferencePage(title, onBackClick = goBack) {
                savedAssistantRoom?.let { target ->
                    ListItem(
                        leadingContent = ListItemContent.Custom {
                            Avatar(
                                AvatarData(
                                    target.roomId.value, target.label, currentAssistantInfo?.avatarUrl ?: currentAssistantInfo?.heroes?.firstOrNull()?.avatarUrl,
                                    AvatarSize.RoomSelectRoomListItem,
                                ), AvatarType.User,
                            )
                        },
                    ) { Text(stringResource(R.string.assistant_for_target, target.label)) }
                }
                if (page in setOf(AssistantSettingsPage.Voice, AssistantSettingsPage.Dot, AssistantSettingsPage.Appearance) &&
                    main != null && voiceSelection?.hasSameConfirmedAssistantAs(main) != true) {
                    Text(stringResource(R.string.assistant_android_target_hint), Modifier.padding(16.dp))
                    AssistantSetupButton(
                        text = stringResource(R.string.assistant_use_android_target, savedAssistantRoom?.label ?: main.roomId.value),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), enabled = canUseVoice,
                        onClick = { scope.launch {
                            if (app.assistantDirectory().navigation(sessionId).first().main?.hasSameConfirmedAssistantAs(main) == true) {
                                prefs.setAndroidAssistantChat(main)
                            }
                        } },
                    )
                    return@PreferencePage
                }
                when (page) {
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
                        Text(stringResource(R.string.assistant_dot_between), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = ElementTheme.typography.fontBodyMdMedium)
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
                        if (voiceAvailable && chat?.sessionId == sessionId) {
                            PreferenceSwitch(
                                title = stringResource(R.string.screen_assistant_settings_direct_voice),
                                subtitle = if (canUseVoice) null else stringResource(R.string.screen_assistant_voice_direct),
                                isChecked = chat.voiceEnabled,
                                enabled = canUseVoice,
                                onCheckedChange = { enabled -> scope.launch {
                                    prefs.setAndroidAssistantDirectVoice(chat, enabled)
                                } },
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
                                    subtitle = stringResource(if (paired) R.string.screen_assistant_wake_word_lock_screen_description else R.string.assistant_locked_pair_hint),
                                    enabled = chat.wakeWordWhileLocked || paired,
                                    isChecked = chat.wakeWordWhileLocked,
                                    onCheckedChange = { scope.launch { prefs.setAndroidAssistantWakeWhileLocked(chat, it) } },
                                )
                            }
                        }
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
                        activeAttempt?.let { attempt ->
                            SettingsItem(R.string.screen_assistant_voice_reopen) { if (controller.canReopen(attempt)) AssistantVoiceService.reopen(attempt) }
                        }
                        SettingsItem(R.string.screen_assistant_settings_system) { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
                        SpeechTimeoutSetting(voiceOptions.speechTimeoutSeconds) { scope.launch { prefs.setAssistantSpeechTimeout(it) } }
                    }
                    AssistantSettingsPage.Tools -> {
                        val chat = selectedNode?.takeIf { paired && main != null && it.hasSameTargetAs(main) }
                        if (main != null) {
                            if (chat == null) {
                                Text(stringResource(R.string.assistant_phone_unpaired), Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                                AssistantSetupButton(text = stringResource(R.string.assistant_pair_phone), modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    onClick = { pairPhone = true })
                            } else {
                                NodeConnection(app, chat.copy(confirmedAssistantUserId = main.confirmedAssistantUserId,
                                    confirmedAssistantDeviceId = main.confirmedAssistantDeviceId))
                                PreferenceSwitch(
                                    title = stringResource(R.string.assistant_phone_enabled),
                                    subtitle = stringResource(R.string.screen_network_settings_switch_description),
                                    isChecked = chat.networkNodeEnabled,
                                    onCheckedChange = { enabled -> scope.launch { prefs.setAssistantNetworkNodeEnabled(chat, enabled) } },
                                )
                            }
                            SettingsItem(R.string.assistant_apps_devices, enabled = chat != null) { page = AssistantSettingsPage.Apps }
                            SettingsItem(R.string.screen_network_settings_title, enabled = chat != null) {
                                startActivity(Intent(this@AssistantSettingsActivity, AssistantSettingsActivity::class.java)
                                    .putExtra("sessionId", sessionId.value).putExtra("networkSettings", true))
                            }
                        }
                    }
                    AssistantSettingsPage.Apps -> {
                        val chat = selectedNode?.takeIf { paired && main != null && it.hasSameTargetAs(main) }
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
        if (pairPhone && main != null) {
            AssistantNodePairingDialog(main, app.assistantNodeCoordinator(), onDismiss = { pairPhone = false },
                prepare = {
                    val current = app.assistantDirectory().navigation(sessionId).first().main
                    (current?.hasSameConfirmedAssistantAs(main) == true).also { matches ->
                        if (matches) {
                            val saved = app.assistantNodeCoordinator().observeSavedBinding(sessionId, main.roomId).first()
                            if (saved != null && !saved.matchesMain(main)) prefs.setAssistantChatEnabled(main, false)
                            prefs.setAssistantChatEnabled(main, true)
                        }
                    }
                },
                onPaired = { prefs.setAssistantNetworkNodeEnabled(main, true) },
            )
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
        DotChoiceSetting(
            title = R.string.screen_assistant_dot_text_on_start,
            value = options.textOnStart,
            options = AssistantOverlayOptions.TextOnStart.entries,
            label = { it.label() },
            onSelect = { value -> update { it.copy(textOnStart = value) } },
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
    DotChoiceSetting(title, action, AssistantOverlayOptions.Action.entries, { it.label() }, onSelect)
}

@Composable
private fun <T> DotChoiceSetting(@StringRes title: Int, value: T, options: List<T>, label: (T) -> Int, onSelect: (T) -> Unit) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    SettingsItem(title, stringResource(label(value))) { choosing = true }
    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text(stringResource(title)) },
        text = {
            Column {
                options.forEach { option ->
                    ListItem(
                        modifier = Modifier.semantics { selected = option == value },
                        trailingContent = if (option == value) ListItemContent.Icon(IconSource.Vector(CompoundIcons.Check())) else null,
                        onClick = { choosing = false; onSelect(option) },
                    ) { Text(stringResource(label(option))) }
                }
            }
        },
        confirmButton = { TextButton(text = stringResource(CommonStrings.action_cancel), onClick = { choosing = false }) },
    )
}

@StringRes
private fun AssistantOverlayOptions.TextOnStart.label(): Int = when (this) {
    AssistantOverlayOptions.TextOnStart.Off -> R.string.screen_assistant_dot_text_off
    AssistantOverlayOptions.TextOnStart.WithControls -> R.string.screen_assistant_dot_text_with_controls
    AssistantOverlayOptions.TextOnStart.AlongsideDot -> R.string.screen_assistant_dot_text_alongside
}

private enum class AssistantSettingsPage(@StringRes val title: Int) {
    Apps(R.string.assistant_apps_devices),
    Dot(R.string.assistant_dot_title),

    Voice(R.string.screen_assistant_settings_voice),
    Tools(R.string.assistant_home_phone),
    Appearance(R.string.screen_assistant_settings_appearance),
}

@Composable
internal fun AssistantSetupButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    androidx.compose.material3.Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
            containerColor = ElementTheme.colors.bgAccentRest, contentColor = ElementTheme.colors.textOnSolidPrimary,
        ),
    ) { Text(text, style = ElementTheme.typography.fontBodyLgMedium) }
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
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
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
}

@Composable
internal fun AssistantRoomPicker(
    @StringRes pickerTitle: Int,
    rooms: List<RoomSummary>,
    replacingMain: Boolean,
    onDismiss: () -> Unit,
    onSelect: (RoomSummary) -> Unit,
    hint: Int = R.string.assistant_primary_hint,
    selectImmediately: Boolean = false,
) {
    val search = rememberTextFieldState()
    val query = search.text.toString()
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val filtered = remember(rooms, query) { rooms.filter { it.settingsName().contains(query.trim(), ignoreCase = true) } }
    val choice = filtered.firstOrNull { it.roomId.value == selectedId }
    io.element.android.libraries.designsystem.theme.components.Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            io.element.android.libraries.designsystem.theme.components.TopAppBar(
                titleStr = stringResource(pickerTitle),
                navigationIcon = { io.element.android.libraries.designsystem.components.button.BackButton(onClick = onDismiss) },
            )
        },
        bottomBar = {
            if (!selectImmediately) Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
                if (choice != null && replacingMain) {
                    Text(stringResource(R.string.assistant_replace_permissions, choice.settingsName()), Modifier.padding(bottom = 12.dp))
                }
                AssistantSetupButton(
                    text = choice?.let { stringResource(R.string.assistant_check_named, it.settingsName()) }
                        ?: stringResource(R.string.assistant_check_apply),
                    modifier = Modifier.fillMaxWidth(), enabled = choice != null, onClick = { choice?.let(onSelect) },
                )
            }
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxWidth().padding(padding)) {
            item {
                if (!selectImmediately) Text(stringResource(hint), Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                TextField(state = search, label = stringResource(if (selectImmediately) R.string.assistant_search_chats else CommonStrings.action_search),
                    lineLimits = TextFieldLineLimits.SingleLine, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            }
            if (filtered.isEmpty()) item { Text(stringResource(R.string.screen_assistant_settings_no_matches), Modifier.padding(16.dp)) }
            items(filtered, key = { it.roomId.value }) { room ->
                val isSelected = room == choice
                ListItem(
                    modifier = Modifier
                        .background(if (isSelected) ElementTheme.colors.iconAccentPrimary.copy(alpha = 0.1f) else androidx.compose.ui.graphics.Color.Transparent)
                        .semantics { selected = isSelected },
                    leadingContent = ListItemContent.Custom {
                        Avatar(AvatarData(room.roomId.value, room.settingsName(), room.info.avatarUrl ?: room.info.heroes.firstOrNull()?.avatarUrl,
                            AvatarSize.RoomSelectRoomListItem), AvatarType.User)
                    },
                    supportingContent = if (selectImmediately) ({ Text(stringResource(R.string.assistant_encrypted_dm)) }) else null,
                    trailingContent = if (selectImmediately) null else ListItemContent.Custom { androidx.compose.material3.RadioButton(
                        selected = isSelected, onClick = null,
                        colors = androidx.compose.material3.RadioButtonDefaults.colors(selectedColor = ElementTheme.colors.iconAccentPrimary),
                    ) },
                    onClick = { if (selectImmediately) onSelect(room) else selectedId = room.roomId.value },
                ) { Text(room.settingsName()) }
            }
        }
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

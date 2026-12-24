/* SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial. */

package io.element.android.x.assistant

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.libraries.designsystem.components.list.ListItemContent
import io.element.android.libraries.designsystem.components.preferences.PreferencePage
import io.element.android.libraries.designsystem.components.preferences.PreferenceSwitch
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Icon
import io.element.android.libraries.designsystem.theme.components.IconButton
import io.element.android.libraries.designsystem.theme.components.IconSource
import io.element.android.libraries.designsystem.theme.components.ListItem
import io.element.android.libraries.designsystem.theme.components.ListSectionHeader
import io.element.android.libraries.designsystem.theme.components.ListSupportingText
import io.element.android.libraries.designsystem.theme.components.ListSupportingTextDefaults
import io.element.android.libraries.designsystem.theme.components.Switch
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.designsystem.theme.components.TextButton
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantWifiGrant
import io.element.android.libraries.preferences.api.store.AssistantWifiBand
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.x.R
import io.element.android.x.di.AppBindings
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

@Composable
internal fun AssistantNetworkSettings(
    app: AppBindings,
    chat: AssistantChat?,
    refresh: Int,
    openAndroidAppPermissions: () -> Unit,
    openAndroidLocationSettings: () -> Unit,
    onBack: () -> Unit,
) {
    val prefs = app.preferencesStore()
    val network = app.toolboxGoECharger()
    val scope = rememberCoroutineScope()
    val wifi = network.wifi
    val observedConnection by wifi.connection.collectAsState()
    val observedBand by wifi.activeBand.collectAsState()
    var hasIdentityPermission by remember(wifi, refresh) { mutableStateOf(wifi.hasIdentityPermission()) }
    var hasLocalPermission by remember(network, refresh) { mutableStateOf(network.hasPermission()) }
    val locationEnabled = remember(wifi, refresh) { wifi.isLocationEnabled() }
    val requestIdentity = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasIdentityPermission = wifi.hasIdentityPermission()
    }
    val requestLocal = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasLocalPermission = network.hasPermission()
    }
    DisposableEffect(wifi, refresh, hasIdentityPermission) {
        val observation = if (hasIdentityPermission) wifi.observe() else null
        if (observation != null) wifi.refresh()
        onDispose { observation?.close() }
    }
    var page by rememberSaveable { mutableStateOf(NetworkSettingsPage.Menu) }
    val goBack = { if (page == NetworkSettingsPage.Menu) onBack() else page = NetworkSettingsPage.Menu }
    BackHandler(page != NetworkSettingsPage.Menu, onBack = goBack)

    val supported = network.isSupported()
    val approved = chat?.approvedWifiAccessPoints.orEmpty()
    val currentConnection = observedConnection?.takeIf { it == wifi.current() }
    val currentPoint = currentConnection?.accessPoint
    val currentBand = observedBand?.takeIf { it.connection == currentConnection }?.band
    val savedBands = key(chat?.sessionId, chat?.roomId) {
        remember(prefs, chat?.sessionId, chat?.roomId) {
            chat?.let(prefs::getAssistantWifiAccessPointBandsFlow) ?: flowOf(emptyMap())
        }.collectAsState(initial = emptyMap()).value
    }
    val approvedCurrentKey = currentPoint?.key?.takeIf { it in approved }
    val previousBand = approvedCurrentKey?.let(savedBands::get)
    LaunchedEffect(chat?.sessionId, chat?.roomId, approvedCurrentKey, currentBand, previousBand) {
        if (chat != null && approvedCurrentKey != null && currentBand != null && currentBand != previousBand) {
            prefs.rememberAssistantWifiAccessPointBand(chat, approvedCurrentKey, currentBand)
        }
    }
    val showCharger = page == NetworkSettingsPage.Charger && chat != null && supported
    val showPermissions = page == NetworkSettingsPage.Permissions && supported
    val chargerCount = chat?.goEChargerSerials.orEmpty().size
    val pluginEnabled = chat != null && AndroidToolCapabilities.NETWORK in chat.toolCapabilities
    val status = when {
        !supported -> R.string.screen_network_settings_unsupported
        chat == null -> R.string.screen_assistant_settings_tools_require_chat
        !chat.networkAccessAllowed -> R.string.network_access_paused
        !chat.networkNodeEnabled -> R.string.screen_network_settings_off
        !hasIdentityPermission || !hasLocalPermission -> R.string.screen_network_settings_permission_required
        !locationEnabled -> R.string.screen_network_settings_location_off
        currentPoint == null -> R.string.screen_network_settings_waiting_for_wifi
        currentPoint.key !in approved -> R.string.screen_network_settings_wifi_not_approved
        chargerCount > 0 && !chat.hasChargerAt(currentPoint.key) -> R.string.screen_network_settings_go_e_unlinked
        else -> R.string.screen_network_settings_ready
    }
    val title = when {
        page == NetworkSettingsPage.AccessPoints && supported && chat != null -> R.string.screen_network_settings_known_wifi
        showCharger -> R.string.screen_network_settings_go_e
        showPermissions -> R.string.screen_network_settings_permissions
        else -> R.string.screen_network_settings_title
    }
    PreferencePage(stringResource(title), onBackClick = goBack) {
        if (showCharger) {
            key(chat.sessionId, chat.roomId) {
                GoEChargerSettings(
                    saved = chat.goEChargerSerials,
                    approved = approved,
                    currentKey = approvedCurrentKey,
                    grants = chat.deviceWifiGrants,
                    onSave = { serial, enabled -> scope.launch { prefs.setAssistantGoECharger(chat, serial, enabled) } },
                    onGrant = { grant, enabled ->
                        if (!enabled || grant.accessPointKey == wifi.current()?.accessPoint?.key) {
                            scope.launch { prefs.setAssistantWifiGrant(chat, grant, enabled) }
                        }
                    },
                )
                PreferenceSwitch(
                    title = stringResource(R.string.screen_network_settings_go_e_stop),
                    subtitle = stringResource(R.string.screen_network_settings_go_e_stop_description),
                    isChecked = AndroidToolCapabilities.NETWORK_DEVICE_STOP in chat.toolCapabilities,
                    onCheckedChange = { enabled ->
                        scope.launch { prefs.setAssistantToolEnabled(chat, AndroidToolCapabilities.NETWORK_DEVICE_STOP, enabled) }
                    },
                )
            }
        } else if (showPermissions) {
            NetworkPermissionDetails(
                requiresLocalPermission = Build.VERSION.SDK_INT >= 37,
                hasLocalPermission = hasLocalPermission,
                hasIdentityPermission = hasIdentityPermission,
                locationEnabled = locationEnabled,
                requestLocalPermission = { requestLocal.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) },
                requestIdentityPermission = {
                    requestIdentity.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
                },
                openAndroidAppPermissions = openAndroidAppPermissions,
                openAndroidLocationSettings = openAndroidLocationSettings,
            )
        } else if (page == NetworkSettingsPage.AccessPoints && supported && chat != null) {
            ListSectionHeader(title = stringResource(R.string.screen_network_settings_current_wifi), hasDivider = false)
            ListItem(
                content = { Text(currentPoint?.label ?: stringResource(R.string.screen_network_settings_waiting_for_wifi)) },
                supportingContent = currentBand?.let { { Text(wifiBandLabel(it)) } },
            )
            TextButton(
                text = stringResource(R.string.screen_network_settings_add_wifi),
                enabled = currentPoint != null && currentPoint.key !in approved,
                onClick = {
                    val point = wifi.current()?.accessPoint
                    if (point != null && point == currentPoint) scope.launch { prefs.setAssistantWifiAccessPoint(chat, point.key, point.label) }
                },
            )
            ListSectionHeader(
                title = stringResource(R.string.network_access_approved),
                description = {
                    ListSupportingText(
                        text = stringResource(R.string.screen_network_settings_wifi_help),
                        contentPadding = ListSupportingTextDefaults.Padding.None,
                    )
                },
            )
            if (approved.isEmpty()) ListItem(content = { Text(stringResource(R.string.network_access_empty)) })
            for ((key, label) in approved.entries.sortedWith(compareBy({ it.value }, { it.key }))) {
                val isCurrent = key == currentPoint?.key
                val liveBand = currentBand.takeIf { isCurrent }
                val band = liveBand ?: savedBands[key]
                ListItem(
                    content = { Text(label) },
                    supportingContent = {
                        val description = if (isCurrent) stringResource(R.string.screen_network_settings_current_wifi)
                        else stringResource(R.string.screen_network_settings_wifi_reference, key.take(6).uppercase())
                        val detail = when {
                            liveBand != null -> stringResource(R.string.screen_network_settings_wifi_with_band, description, wifiBandLabel(liveBand))
                            band != null -> stringResource(R.string.screen_network_settings_wifi_with_last_band, description, wifiBandLabel(band))
                            else -> description
                        }
                        Text(detail)
                    },
                    trailingContent = ListItemContent.Custom({
                        IconButton(onClick = { scope.launch { prefs.setAssistantWifiAccessPoint(chat, key, null) } }) {
                            Icon(CompoundIcons.Minus(), contentDescription = stringResource(R.string.network_access_remove, label))
                        }
                    }),
                )
            }
        } else {
            PreferenceSwitch(
                title = stringResource(R.string.network_access_switch),
                subtitle = stringResource(if (chat?.networkAccessAllowed == true) R.string.network_access_description else R.string.network_access_paused),
                enabled = supported && chat != null,
                isChecked = chat?.networkAccessAllowed == true,
                onCheckedChange = { enabled ->
                    if (chat != null) scope.launch { prefs.setAssistantNetworkAccessEnabled(chat, enabled) }
                },
            )
            ListItem(
                enabled = supported && chat != null,
                onClick = { page = NetworkSettingsPage.AccessPoints },
                supportingContent = { Text(stringResource(R.string.network_access_saved, approved.size)) },
                trailingContent = ListItemContent.Icon(IconSource.Vector(CompoundIcons.ChevronRight())),
            ) { Text(stringResource(R.string.screen_network_settings_known_wifi)) }
            NetworkSettingsMenu(
                canConfigurePlugin = supported && chat?.networkAccessAllowed == true,
                status = status,
                pluginEnabled = pluginEnabled,
                chargerCount = chargerCount,
                onPluginEnabledChange = { enabled ->
                    if (chat != null) scope.launch { prefs.setAssistantToolEnabled(chat, AndroidToolCapabilities.NETWORK, enabled) }
                },
                openCharger = { page = NetworkSettingsPage.Charger },
            )
            ListItem(
                enabled = supported,
                onClick = { page = NetworkSettingsPage.Permissions },
                trailingContent = ListItemContent.Icon(IconSource.Vector(CompoundIcons.ChevronRight())),
            ) { Text(stringResource(R.string.screen_network_settings_permissions)) }
        }
    }
}

@Composable
private fun wifiBandLabel(band: AssistantWifiBand) = stringResource(when (band) {
    AssistantWifiBand.GHZ_2_4 -> R.string.screen_network_settings_wifi_band_2_4
    AssistantWifiBand.GHZ_5 -> R.string.screen_network_settings_wifi_band_5
    AssistantWifiBand.GHZ_6 -> R.string.screen_network_settings_wifi_band_6
    AssistantWifiBand.GHZ_60 -> R.string.screen_network_settings_wifi_band_60
})

private enum class NetworkSettingsPage {
    Menu,
    AccessPoints,
    Permissions,
    Charger,
}

@Composable
private fun NetworkPermissionDetails(
    requiresLocalPermission: Boolean,
    hasLocalPermission: Boolean,
    hasIdentityPermission: Boolean,
    locationEnabled: Boolean,
    requestLocalPermission: () -> Unit,
    requestIdentityPermission: () -> Unit,
    openAndroidAppPermissions: () -> Unit,
    openAndroidLocationSettings: () -> Unit,
) {
    val localNetworkStatus = when {
        !requiresLocalPermission -> R.string.screen_network_settings_permission_not_required
        hasLocalPermission -> R.string.screen_network_settings_permission_granted
        else -> R.string.screen_network_settings_permission_missing
    }
    ListItem(
        content = { Text(stringResource(R.string.screen_network_settings_local_network_access)) },
        supportingContent = { Text(stringResource(localNetworkStatus)) },
    )
    if (requiresLocalPermission && !hasLocalPermission) {
        TextButton(text = stringResource(R.string.screen_network_settings_request_permission), onClick = requestLocalPermission)
    }

    val identityStatus = if (hasIdentityPermission) R.string.screen_network_settings_permission_granted
    else R.string.screen_network_settings_permission_missing
    ListItem(
        content = { Text(stringResource(R.string.screen_network_settings_precise_location_access)) },
        supportingContent = {
            Column {
                Text(stringResource(identityStatus))
                Text(stringResource(R.string.screen_network_settings_wifi_identity_description))
            }
        },
    )
    if (!hasIdentityPermission) {
        TextButton(text = stringResource(R.string.screen_network_settings_request_identity), onClick = requestIdentityPermission)
    }

    val locationStatus = if (locationEnabled) R.string.screen_network_settings_system_location_on
    else R.string.screen_network_settings_system_location_off
    ListItem(
        content = { Text(stringResource(R.string.screen_network_settings_system_location)) },
        supportingContent = { Text(stringResource(locationStatus)) },
    )
    if (!locationEnabled) {
        TextButton(text = stringResource(R.string.screen_network_settings_open_location_settings), onClick = openAndroidLocationSettings)
    }
    TextButton(text = stringResource(R.string.screen_network_settings_open_app_permissions), onClick = openAndroidAppPermissions)
}

@Composable
internal fun NodeConnection(app: AppBindings, chat: AssistantChat) = key(chat.sessionId, chat.roomId) {
    val nodes = app.assistantNodeCoordinator()
    var showPairing by rememberSaveable { mutableStateOf(false) }
    val pairing by remember { nodes.observeStatus(chat) }.collectAsState(initial = AssistantToolboxStatus())
    AssistantToolboxConnectionSettings(pairing, nodeEnabled = chat.networkNodeEnabled) { showPairing = true }
    if (showPairing) AssistantNodePairingDialog(chat, nodes, onDismiss = { showPairing = false })
}

@Composable
private fun NetworkSettingsMenu(
    canConfigurePlugin: Boolean,
    @StringRes status: Int,
    pluginEnabled: Boolean,
    chargerCount: Int,
    onPluginEnabledChange: (Boolean) -> Unit,
    openCharger: () -> Unit,
) {
    ListItem(
        enabled = canConfigurePlugin,
        onClick = openCharger,
        supportingContent = {
            Column {
                Text(
                    if (status == R.string.network_access_paused) stringResource(status)
                    else if (chargerCount == 0) stringResource(R.string.screen_network_settings_no_device)
                    else stringResource(R.string.screen_network_settings_devices_configured, chargerCount),
                )
                if (status != R.string.network_access_paused && (pluginEnabled || status == R.string.screen_network_settings_unsupported)) Text(stringResource(status))
            }
        },
        trailingContent = ListItemContent.Custom({
            Switch(checked = pluginEnabled, enabled = canConfigurePlugin, onCheckedChange = onPluginEnabledChange)
        }),
    ) { Text(stringResource(R.string.screen_network_settings_go_e)) }
}

@Composable
internal fun GoEChargerSettings(
    saved: Set<String>,
    approved: Map<String, String>,
    currentKey: String?,
    grants: Set<AssistantWifiGrant>,
    onSave: (String, Boolean) -> Unit,
    onGrant: (AssistantWifiGrant, Boolean) -> Unit,
) {
    var serial by remember { mutableStateOf("") }
    val duplicate = serial in saved
    ListItem(content = { Text(stringResource(R.string.screen_network_settings_go_e_description)) })
    OutlinedTextField(
        value = serial,
        onValueChange = { serial = it.filter { digit -> digit in '0'..'9' }.take(6) },
        label = { Text(stringResource(R.string.screen_network_settings_serial)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        singleLine = true,
        isError = duplicate,
        supportingText = if (duplicate) { { Text(stringResource(R.string.screen_network_settings_duplicate_device)) } } else null,
    )
    TextButton(
        text = stringResource(R.string.screen_network_settings_add_charger),
        enabled = serial.length == 6 && !duplicate,
        onClick = {
            onSave(serial, true)
            serial = ""
        },
    )
    if (saved.isNotEmpty() && currentKey == null) {
        val accessPoints = stringResource(R.string.screen_network_settings_known_wifi)
        ListItem(content = { Text(stringResource(R.string.screen_network_settings_go_e_connect, accessPoints)) })
    }
    for (device in saved.sorted()) {
        ListItem(
            content = { Text(device) },
            trailingContent = ListItemContent.Custom({
                TextButton(text = stringResource(CommonStrings.action_remove), onClick = { onSave(device, false) })
            }),
        )
        for ((key, label) in approved.toSortedMap()) {
            val grant = AssistantWifiGrant.charger(device, key)
            val reference = key.take(6).uppercase()
            if (key == currentKey) {
                PreferenceSwitch(
                    title = stringResource(R.string.screen_network_settings_go_e_allow_here, device),
                    subtitle = stringResource(R.string.screen_network_settings_go_e_point, label, reference),
                    isChecked = grant in grants,
                    onCheckedChange = { onGrant(grant, it) },
                )
            } else if (grant in grants) {
                ListItem(
                    content = { Text(stringResource(R.string.screen_network_settings_go_e_point, label, reference)) },
                    trailingContent = ListItemContent.Custom({
                        TextButton(
                            text = stringResource(R.string.screen_network_settings_go_e_revoke),
                            onClick = { onGrant(grant, false) },
                        )
                    }),
                )
            }
        }
    }
}

@PreviewsDayNight
@Composable
private fun NetworkSettingsPreview() = ElementPreview {
    Column {
        NetworkSettingsMenu(true, R.string.screen_network_settings_waiting_for_wifi, true, 1, {}, {})
    }
}

@PreviewsDayNight
@Composable
private fun GoEChargerSettingsPreview() = ElementPreview {
    Column {
        GoEChargerSettings(
            saved = setOf("000123", "000124"),
            approved = mapOf("aabbcc" to "Studio", "ddeeff" to "Studio"),
            currentKey = "aabbcc",
            grants = setOf(AssistantWifiGrant.charger("000123", "ddeeff")),
            onSave = { _, _ -> },
            onGrant = { _, _ -> },
        )
    }
}

@PreviewsDayNight
@Composable
private fun NetworkPermissionDetailsMissingPreview() = ElementPreview {
    Column {
        NetworkPermissionDetails(
            requiresLocalPermission = true,
            hasLocalPermission = false,
            hasIdentityPermission = false,
            locationEnabled = false,
            requestLocalPermission = {},
            requestIdentityPermission = {},
            openAndroidAppPermissions = {},
            openAndroidLocationSettings = {},
        )
    }
}

@PreviewsDayNight
@Composable
private fun NetworkPermissionDetailsGrantedPreview() = ElementPreview {
    Column {
        NetworkPermissionDetails(
            requiresLocalPermission = true,
            hasLocalPermission = true,
            hasIdentityPermission = true,
            locationEnabled = true,
            requestLocalPermission = {},
            requestIdentityPermission = {},
            openAndroidAppPermissions = {},
            openAndroidLocationSettings = {},
        )
    }
}

@PreviewsDayNight
@Composable
private fun NetworkPermissionDetailsNoRuntimeLocalPermissionPreview() = ElementPreview {
    Column {
        NetworkPermissionDetails(
            requiresLocalPermission = false,
            hasLocalPermission = true,
            hasIdentityPermission = true,
            locationEnabled = true,
            requestLocalPermission = {},
            requestIdentityPermission = {},
            openAndroidAppPermissions = {},
            openAndroidLocationSettings = {},
        )
    }
}

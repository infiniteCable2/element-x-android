/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.Manifest
import android.os.Parcelable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities as Capabilities
import io.element.android.features.androidtoolbox.impl.AndroidLocationPermission
import io.element.android.features.androidtoolbox.impl.AndroidToolCalendar
import io.element.android.features.androidtoolbox.impl.AndroidToolTarget
import io.element.android.features.androidtoolbox.impl.SPOTIFY_PACKAGE
import io.element.android.libraries.designsystem.components.list.ListItemContent
import io.element.android.libraries.designsystem.components.preferences.PreferenceSwitch
import io.element.android.libraries.designsystem.theme.components.ListItem
import io.element.android.libraries.designsystem.theme.components.Switch
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantToolApp
import io.element.android.x.R
import io.element.android.x.di.AppBindings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import java.util.Locale

internal sealed interface AssistantToolboxPage : Parcelable {
    @Parcelize
    data object Root : AssistantToolboxPage

    @Parcelize
    data class Category(val id: String) : AssistantToolboxPage

    @Parcelize
    data class App(val category: String, val packageName: String, val label: String) : AssistantToolboxPage

    @Parcelize
    data object MapsHistory : AssistantToolboxPage

    fun parent(): AssistantToolboxPage? = when (this) {
        Root -> null
        is Category -> Root
        is App -> Category(category)
        MapsHistory -> Category(Capabilities.MAPS)
    }
}

@Composable
internal fun AssistantToolboxSettings(
    app: AppBindings,
    chat: AssistantChat,
    refresh: Int,
    scope: CoroutineScope,
    category: String?,
    appPackage: String?,
    onOpenCategory: (String) -> Unit,
    onOpenApp: (String, String) -> Unit,
    openAndroidNotificationAccess: () -> Unit,
    openAndroidAppPermissions: () -> Unit,
) {
    val prefs = app.preferencesStore()
    val groups = remember { app.androidToolbox().settingsGroups() }
    var permissionRefresh by remember { mutableIntStateOf(0) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionRefresh++ }
    fun setGrant(key: String, enabled: Boolean) {
        scope.launch { prefs.setAssistantToolEnabled(chat, key, enabled) }
    }
    if (category == null) {
        for ((group, title) in toolboxCategories) {
            if (groups[group].orEmpty().isEmpty()) continue
            val enabled = if (group == Capabilities.MAPS) Capabilities.mapsEnabled(chat.toolCapabilities) else group in chat.toolCapabilities
            ListItem(
                trailingContent = ListItemContent.Custom({
                    Switch(checked = enabled, onCheckedChange = { checked ->
                        if (group == Capabilities.MAPS) {
                            scope.launch {
                                if (checked && group !in chat.toolCapabilities && Capabilities.MAPS_NAVIGATION_STATUS !in chat.toolCapabilities) {
                                    prefs.setAssistantToolEnabled(chat, group, true)
                                }
                                prefs.setAssistantToolEnabled(chat, Capabilities.MAPS_DISABLED, !checked)
                            }
                        } else setGrant(group, checked)
                    })
                }),
                onClick = { onOpenCategory(group) },
            ) { Text(stringResource(title)) }
        }
        return
    }
    val details = if (category == Capabilities.MAPS) groups[category].orEmpty() + groups[Capabilities.MAPS_NAVIGATION_STATUS].orEmpty()
    else groups[category].orEmpty()
    val toolTargets = remember { app.androidToolTargets() }
    val media = remember { app.toolboxMediaSessions() }
    val appChoices = remember(category, refresh, permissionRefresh) {
        when (category) {
            Capabilities.MEDIA -> media.candidates()
            Capabilities.NOTIFICATIONS -> toolTargets.notificationCandidates()
            else -> toolTargets.candidates(category)
        }
    }
    val approved = chat.toolApps[category].orEmpty()
    val checksIntentSupport = toolTargets.supportsAppChoice(category)
    val candidates = appChoices.associateBy(AndroidToolTarget::packageName)
    val unverified = stringResource(R.string.screen_assistant_toolbox_compatibility_unverified)
    fun setAppEnabled(packageName: String, label: String, granted: AssistantToolApp?, checked: Boolean) {
        scope.launch {
            val item = granted ?: AssistantToolApp(toolboxAlias(label, approved.map { it.alias }.toSet()), packageName)
            prefs.setAssistantToolApp(chat, category, item, checked)
        }
    }
    if (appPackage != null) {
        val candidate = candidates[appPackage]
        val granted = approved.firstOrNull { it.packageName == appPackage }
        if (candidate == null && granted == null) {
            Text(unverified)
            return
        }
        val label = candidate?.label ?: appPackage
        PreferenceSwitch(
            title = stringResource(R.string.screen_assistant_toolbox_allow_app),
            subtitle = granted?.alias,
            isChecked = granted?.enabled == true,
            onCheckedChange = { setAppEnabled(appPackage, label, granted, it) },
        )
        if (granted == null) return
        PreferenceSwitch(
            title = stringResource(R.string.screen_assistant_toolbox_default_app, label),
            isChecked = chat.toolDefaultAppAliases[category] == granted.alias,
            onCheckedChange = { enabled -> scope.launch { prefs.setAssistantToolDefaultApp(chat, category, granted.alias.takeIf { enabled }) } },
        )
        for (definition in details.filter { it.requiresTargetApp && (it.command != "media.item.open" || appPackage == SPOTIFY_PACKAGE) }) {
            val command = definition.command
            val alreadyGranted = command in granted.commands
            val compatible = !checksIntentSupport || candidate?.supportedCommands?.contains(command) == true
            if (!compatible && !alreadyGranted) continue
            PreferenceSwitch(
                title = toolboxCommandLabel(command),
                subtitle = unverified.takeUnless { compatible },
                isChecked = alreadyGranted,
                onCheckedChange = { enabled -> scope.launch { prefs.setAssistantToolAppAction(chat, category, granted.alias, command, enabled) } },
            )
        }
        return
    }
    val calendars by produceState(emptyList<AndroidToolCalendar>(), category, refresh, permissionRefresh) {
        if (category == Capabilities.CALENDAR) value = app.toolboxCalendars().candidates()
    }
    if (category == Capabilities.LOCATION) {
        val context = LocalContext.current
        val permission = remember(context, refresh, permissionRefresh) { AndroidLocationPermission.read(context) }
        val permissionLabel = when (permission) {
            AndroidLocationPermission.None -> R.string.screen_assistant_toolbox_location_permission_none
            AndroidLocationPermission.Approximate -> R.string.screen_assistant_toolbox_location_permission_approximate
            AndroidLocationPermission.Precise -> R.string.screen_assistant_toolbox_location_permission_precise
        }
        ListItem(supportingContent = { Text(stringResource(permissionLabel)) }) {
            Text(stringResource(R.string.screen_assistant_toolbox_location_permission_title))
        }
        if (permission != AndroidLocationPermission.Precise) {
            val requestLabel = if (permission == AndroidLocationPermission.Approximate) {
                R.string.screen_assistant_toolbox_location_permission_upgrade
            } else {
                R.string.screen_assistant_toolbox_location_access
            }
            ListItem(onClick = {
                permissions.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
            }) {
                Text(stringResource(requestLabel))
            }
        }
        ListItem(onClick = openAndroidAppPermissions) {
            Text(stringResource(R.string.screen_assistant_toolbox_location_settings))
        }
        PreferenceSwitch(
            title = stringResource(R.string.screen_assistant_toolbox_location_precise),
            subtitle = stringResource(R.string.screen_assistant_toolbox_location_precise_description),
            isChecked = Capabilities.LOCATION_PRECISE in chat.toolCapabilities,
            onCheckedChange = { setGrant(Capabilities.LOCATION_PRECISE, it) },
        )
        val backgroundPermission = remember(context, refresh, permissionRefresh) { AndroidLocationPermission.readBackground(context) }
        val backgroundEnabled = Capabilities.LOCATION_BACKGROUND in chat.toolCapabilities
        PreferenceSwitch(
            title = stringResource(R.string.screen_assistant_toolbox_location_background),
            subtitle = stringResource(R.string.screen_assistant_toolbox_location_background_description),
            isChecked = backgroundEnabled,
            onCheckedChange = { setGrant(Capabilities.LOCATION_BACKGROUND, it) },
        )
        if (backgroundEnabled && backgroundPermission == AndroidLocationPermission.None) {
            ListItem(onClick = openAndroidAppPermissions) {
                Text(stringResource(R.string.screen_assistant_toolbox_location_background_settings))
            }
        }
    }
    if (category == Capabilities.CALENDAR) {
        ListItem(onClick = { permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR)) }) {
            Text(stringResource(R.string.screen_assistant_toolbox_calendar_access))
        }
        for (calendar in calendars) {
            PreferenceSwitch(title = calendar.label, isChecked = calendar.id in chat.toolCalendarIds, onCheckedChange = { enabled ->
                scope.launch { prefs.setAssistantToolCalendar(chat, calendar.id, enabled) }
            })
        }
    }
    if (category == Capabilities.MEDIA) {
        ListItem(onClick = openAndroidNotificationAccess) { Text(stringResource(R.string.screen_assistant_toolbox_media_access)) }
        if (appChoices.isEmpty()) Text(stringResource(R.string.screen_assistant_toolbox_media_empty))
    }
    if (category == Capabilities.NOTIFICATIONS) {
        ListItem(onClick = openAndroidNotificationAccess) { Text(stringResource(R.string.screen_assistant_toolbox_notifications_access)) }
    }
    if (category == Capabilities.CLOCK) {
        ListItem(onClick = openAndroidNotificationAccess) { Text(stringResource(R.string.screen_assistant_toolbox_timer_access)) }
    }
    if (category == Capabilities.DEVICE) {
        PreferenceSwitch(title = stringResource(R.string.screen_assistant_toolbox_light), isChecked = Capabilities.DEVICE_LIGHT in chat.toolCapabilities,
            onCheckedChange = { setGrant(Capabilities.DEVICE_LIGHT, it) })
        PreferenceSwitch(title = stringResource(R.string.screen_assistant_toolbox_pressure),
            isChecked = Capabilities.DEVICE_PRESSURE in chat.toolCapabilities, onCheckedChange = { setGrant(Capabilities.DEVICE_PRESSURE, it) })
        PreferenceSwitch(
            title = stringResource(R.string.screen_assistant_toolbox_acceleration),
            isChecked = Capabilities.DEVICE_ACCELERATION in chat.toolCapabilities,
            onCheckedChange = { setGrant(Capabilities.DEVICE_ACCELERATION, it) },
        )
        PreferenceSwitch(
            title = stringResource(R.string.screen_assistant_toolbox_gyroscope),
            isChecked = Capabilities.DEVICE_GYROSCOPE in chat.toolCapabilities,
            onCheckedChange = { setGrant(Capabilities.DEVICE_GYROSCOPE, it) },
        )
    }
    for (definition in details.filterNot { it.requiresTargetApp }) {
        val mapsStatus = definition.command == Capabilities.MAPS_NAVIGATION_STATUS
        val legacyMaps = category == Capabilities.MAPS && definition.enabledWithLegacyGroup && !mapsStatus
        val selected = when {
            mapsStatus -> definition.command in chat.toolCapabilities
            legacyMaps -> category in chat.toolCapabilities && definition.isSelected(chat.toolCapabilities)
            else -> definition.isSelected(chat.toolCapabilities)
        }
        PreferenceSwitch(title = toolboxCommandLabel(definition.command), isChecked = selected, onCheckedChange = { checked ->
            if (legacyMaps && checked && category !in chat.toolCapabilities) {
                scope.launch {
                    for (legacy in details.filter { it.enabledWithLegacyGroup && it.command != Capabilities.MAPS_NAVIGATION_STATUS }) {
                        prefs.setAssistantToolEnabled(chat, legacy.selectionKey, legacy.command != definition.command)
                    }
                    prefs.setAssistantToolEnabled(chat, category, true)
                }
            } else setGrant(if (mapsStatus) definition.command else definition.selectionKey,
                if (mapsStatus) checked else checked != definition.enabledWithLegacyGroup)
        })
    }
    if (checksIntentSupport && candidates.isEmpty() && approved.isEmpty()) {
        Text(stringResource(R.string.screen_assistant_toolbox_no_confirmed_apps))
    }
    for (packageName in candidates.keys + approved.map { it.packageName }) {
        val candidate = candidates[packageName]
        val label = candidate?.label ?: packageName
        val granted = approved.firstOrNull { it.packageName == packageName }
        val subtitle = if (checksIntentSupport && candidate == null) {
            listOfNotNull(granted?.alias, unverified).joinToString(" · ")
        } else granted?.alias
        ListItem(
            supportingContent = subtitle?.let { { Text(it) } },
            trailingContent = ListItemContent.Custom({
                Switch(checked = granted?.enabled == true, onCheckedChange = { setAppEnabled(packageName, label, granted, it) })
            }),
            onClick = { onOpenApp(packageName, label) },
        ) { Text(label) }
    }
}

private fun toolboxAlias(label: String, used: Set<String>): String {
    val base = label.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(35).ifBlank { "app" }
    return if (base !in used) base else generateSequence(2) { it + 1 }.map { "$base-$it" }.first { it !in used }
}

@StringRes
internal fun toolboxCategoryTitle(category: String?): Int = category?.let(toolboxCategories::get) ?: R.string.screen_assistant_settings_tools

private val toolboxCategories = linkedMapOf(
    Capabilities.MAPS to R.string.screen_assistant_toolbox_maps,
    Capabilities.CLOCK to R.string.screen_assistant_toolbox_clock,
    Capabilities.CALENDAR to R.string.screen_assistant_toolbox_calendar,
    Capabilities.SMS to R.string.screen_assistant_toolbox_sms,
    Capabilities.EMAIL to R.string.screen_assistant_toolbox_email,
    Capabilities.PHONE to R.string.screen_assistant_toolbox_phone,
    Capabilities.MEDIA to R.string.screen_assistant_toolbox_media,
    Capabilities.LOCATION to R.string.screen_assistant_toolbox_location,
    Capabilities.DEVICE to R.string.screen_assistant_toolbox_device,
    Capabilities.NOTIFICATIONS to R.string.screen_assistant_toolbox_notifications,
)

@Composable
private fun toolboxCommandLabel(command: String): String = stringResource(when (command) {
    "maps.search" -> R.string.screen_assistant_toolbox_maps_search
    "maps.directions" -> R.string.screen_assistant_toolbox_maps_directions
    "maps.navigate" -> R.string.screen_assistant_toolbox_maps_navigate
    "maps.show" -> R.string.screen_assistant_toolbox_maps_show
    "maps.street_view" -> R.string.screen_assistant_toolbox_maps_street_view
    "maps.shortlist" -> R.string.screen_assistant_toolbox_maps_shortlist
    Capabilities.MAPS_NAVIGATION_STATUS -> R.string.screen_assistant_settings_maps_status
    "clock.alarm.set" -> R.string.screen_assistant_toolbox_alarm_set
    "clock.alarm.show" -> R.string.screen_assistant_toolbox_alarm_show
    "clock.alarm.dismiss" -> R.string.screen_assistant_toolbox_alarm_dismiss
    "clock.alarm.snooze" -> R.string.screen_assistant_toolbox_alarm_snooze
    Capabilities.CLOCK_ALARM_NEXT -> R.string.screen_assistant_toolbox_alarm_next
    "clock.timer.set" -> R.string.screen_assistant_toolbox_timer_set
    "clock.timer.show" -> R.string.screen_assistant_toolbox_timer_show
    "clock.timer.dismiss" -> R.string.screen_assistant_toolbox_timer_dismiss
    Capabilities.CLOCK_TIMER_CURRENT -> R.string.screen_assistant_toolbox_timer_list
    "calendar.event.draft" -> R.string.screen_assistant_toolbox_calendar_draft
    "calendar.events.list" -> R.string.screen_assistant_toolbox_calendar_list
    "messages.sms.draft" -> R.string.screen_assistant_toolbox_sms_draft
    "messages.email.draft" -> R.string.screen_assistant_toolbox_email_draft
    "phone.dial" -> R.string.screen_assistant_toolbox_dial
    "media.playback.status" -> R.string.screen_assistant_toolbox_media_status
    "media.playback.play" -> R.string.screen_assistant_toolbox_media_play
    "media.playback.pause" -> R.string.screen_assistant_toolbox_media_pause
    "media.playback.next" -> R.string.screen_assistant_toolbox_media_next
    "media.playback.previous" -> R.string.screen_assistant_toolbox_media_previous
    "media.item.open" -> R.string.screen_assistant_toolbox_media_open_item
    "device.status" -> R.string.screen_assistant_toolbox_device_status
    "device.sensors.read" -> R.string.screen_assistant_toolbox_device_sensors
    "android.notifications.read" -> R.string.screen_assistant_toolbox_notifications_read
    else -> R.string.screen_assistant_toolbox_location_read
})

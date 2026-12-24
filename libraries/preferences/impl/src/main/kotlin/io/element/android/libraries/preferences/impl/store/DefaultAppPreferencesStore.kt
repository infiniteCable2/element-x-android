/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2023-2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.preferences.impl.store

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.libraries.core.meta.BuildMeta
import io.element.android.libraries.core.meta.BuildType
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.media.MediaPreviewValue
import io.element.android.libraries.matrix.api.tracing.LogLevel
import io.element.android.libraries.matrix.api.tracing.TraceLogPack
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantWifiGrant
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions
import io.element.android.libraries.preferences.api.store.AssistantToolApp
import io.element.android.libraries.preferences.api.store.AssistantVoiceOptions
import io.element.android.libraries.preferences.api.store.AssistantWifiBand
import io.element.android.libraries.preferences.api.store.MessageTextSize
import io.element.android.libraries.preferences.api.store.NotificationSound
import io.element.android.libraries.preferences.api.store.NotificationSound.Companion.toStored
import io.element.android.libraries.preferences.api.store.NotificationSoundChannelConfig
import io.element.android.libraries.preferences.api.store.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val developerModeKey = booleanPreferencesKey("developerMode")
private val customElementCallBaseUrlKey = stringPreferencesKey("elementCallBaseUrl")
private val themeKey = stringPreferencesKey("theme")
private val messageTextSizeKey = intPreferencesKey("messageTextSize")
private val hideInviteAvatarsKey = booleanPreferencesKey("hideInviteAvatars")
private val otherAccountsExpandedKey = booleanPreferencesKey("otherAccountsExpanded")
private val assistantChatSessionKey = stringPreferencesKey("assistantChatSession")
private val assistantWakeWordKey = booleanPreferencesKey("assistantWakeWord")
private val assistantWakeWordWhileLockedKey = booleanPreferencesKey("assistantWakeWordWhileLocked")
private val assistantOverlayTransparencyKey = intPreferencesKey("assistantOverlayTransparency")
private val assistantOverlayFontSizeKey = intPreferencesKey("assistantOverlayFontSize")
private val assistantSpeechTimeoutKey = intPreferencesKey("assistantSpeechTimeout")
private val assistantTapKey = stringPreferencesKey("assistantDotTap")
private val assistantHoldKey = stringPreferencesKey("assistantDotHold")
private val assistantIdleDotKey = booleanPreferencesKey("assistantIdleDot")
private val assistantOpenControlsKey = booleanPreferencesKey("assistantOpenControls")
private val assistantTextOnStartKey = stringPreferencesKey("assistantTextOnStart")
private val assistantControlsOrientationKey = stringPreferencesKey("assistantControlsOrientation")
private val assistantChatRoomKey = stringPreferencesKey("assistantChatRoom")
private val assistantVoiceEnabledKey = booleanPreferencesKey("assistantVoiceEnabled")
private val androidAssistantSelectionSetKey = booleanPreferencesKey("androidAssistantSelectionSet")
private val androidAssistantSessionKey = stringPreferencesKey("androidAssistantSession")
private val androidAssistantRoomKey = stringPreferencesKey("androidAssistantRoom")
private val androidAssistantUserKey = stringPreferencesKey("androidAssistantUser")
private val androidAssistantDeviceKey = stringPreferencesKey("androidAssistantDevice")
private val androidAssistantVoiceEnabledKey = booleanPreferencesKey("androidAssistantVoiceEnabled")
private val androidAssistantWakeWhileLockedKey = booleanPreferencesKey("androidAssistantWakeWhileLocked")
private val assistantToolCapabilitiesKey = stringSetPreferencesKey("assistantToolCapabilities")
private val assistantToolboxEnabledKey = booleanPreferencesKey("assistantToolboxEnabled")
private val assistantMapsNavigationHistoryKey = booleanPreferencesKey("assistantMapsNavigationHistory")
private val assistantToolDefaultsKey = stringSetPreferencesKey("assistantToolDefaults")
private val assistantToolAppsKey = stringSetPreferencesKey("assistantToolApps")
private val assistantToolAppActionsKey = stringSetPreferencesKey("assistantToolAppActions")
private val assistantDisabledToolAppsKey = stringSetPreferencesKey("assistantDisabledToolApps")
private val assistantToolCalendarsKey = stringSetPreferencesKey("assistantToolCalendars")
private val assistantGoEChargerKey = stringPreferencesKey("assistantGoECharger")
private val assistantGoEChargersKey = stringSetPreferencesKey("assistantGoEChargers")
private val assistantNetworkAccessEnabledKey = booleanPreferencesKey("assistantNetworkAccessEnabled")
private val assistantNetworkNodeEnabledKey = booleanPreferencesKey("assistantNetworkNodeEnabled")
private val assistantWifiGrantsKey = stringSetPreferencesKey("assistantWifiGrants")
private val assistantWifiAccessPointsKey = stringSetPreferencesKey("assistantWifiAccessPoints")
private val assistantWifiAccessPointBandsKey = stringSetPreferencesKey("assistantWifiAccessPointBands")
private val timelineMediaPreviewValueKey = stringPreferencesKey("timelineMediaPreviewValue")
private val liveLocationMinimumDistanceUpdateKey = intPreferencesKey("liveLocationMinimumDistanceUpdate")
private val logLevelKey = stringPreferencesKey("logLevel")
private val traceLogPacksKey = stringPreferencesKey("traceLogPacks")
private val homeserverHistoryKey = stringPreferencesKey("homeserverHistory")
private val messageSoundUriKey = stringPreferencesKey("notificationMessageSoundUri")
private val messageSoundChannelVersionKey = intPreferencesKey("notificationMessageSoundChannelVersion")
private val messageSoundDisplayNameKey = stringPreferencesKey("notificationMessageSoundDisplayName")
private val callRingtoneUriKey = stringPreferencesKey("notificationCallRingtoneUri")
private val callRingtoneChannelVersionKey = intPreferencesKey("notificationCallRingtoneChannelVersion")
private val callRingtoneDisplayNameKey = stringPreferencesKey("notificationCallRingtoneDisplayName")

// URLs never contain a newline, so it is a safe delimiter to persist an ordered list in a single String.
private const val HOMESERVER_HISTORY_DELIMITER = "\n"
private const val MAX_HOMESERVER_HISTORY_SIZE = 20

@ContributesBinding(AppScope::class)
class DefaultAppPreferencesStore(
    private val buildMeta: BuildMeta,
    preferenceDataStoreFactory: PreferenceDataStoreFactory,
) : AppPreferencesStore {
    private val store = preferenceDataStoreFactory.create("elementx_preferences")

    override fun getAssistantWakeWordEnabledFlow(): Flow<Boolean> = store.data.map { it[assistantWakeWordKey] ?: false }.distinctUntilChanged()

    override suspend fun setAssistantWakeWordEnabled(enabled: Boolean) {
        store.edit { it[assistantWakeWordKey] = enabled }
    }

    override fun getAssistantOverlayTransparencyFlow(): Flow<Int> =
        store.data.map { (it[assistantOverlayTransparencyKey] ?: 0).coerceIn(0, 60) }.distinctUntilChanged()

    override suspend fun setAssistantOverlayTransparency(percent: Int) {
        store.edit { it[assistantOverlayTransparencyKey] = percent.coerceIn(0, 60) }
    }

    override fun getAssistantVoiceOptionsFlow(): Flow<AssistantVoiceOptions> = store.data.map {
        AssistantVoiceOptions(
            fontPercent = it[assistantOverlayFontSizeKey] ?: 100,
            speechTimeoutSeconds = it[assistantSpeechTimeoutKey] ?: 0,
            overlay = it.assistantOverlayOptions(),
        ).normalised()
    }.distinctUntilChanged()

    override suspend fun setAssistantOverlayFontSize(percent: Int) {
        store.edit { it[assistantOverlayFontSizeKey] = percent.coerceIn(AssistantVoiceOptions.fontSizes) }
    }

    override suspend fun setAssistantSpeechTimeout(seconds: Int) {
        store.edit { it[assistantSpeechTimeoutKey] = AssistantVoiceOptions(speechTimeoutSeconds = seconds).normalised().speechTimeoutSeconds }
    }

    override suspend fun updateAssistantOverlayOptions(update: (AssistantOverlayOptions) -> AssistantOverlayOptions) {
        store.edit {
            val options = update(it.assistantOverlayOptions())
            it[assistantTapKey] = options.tap.name
            it[assistantHoldKey] = options.hold.name
            it[assistantIdleDotKey] = options.showIdleDot
            it[assistantOpenControlsKey] = options.openControlsOnStart
            it[assistantTextOnStartKey] = options.textOnStart.name
            it[assistantControlsOrientationKey] = options.orientation.name
        }
    }

    private fun Preferences.assistantOverlayOptions() = AssistantOverlayOptions(
        showIdleDot = this[assistantIdleDotKey] ?: false,
        tap = AssistantOverlayOptions.Action.entries.firstOrNull { it.name == this[assistantTapKey] } ?: AssistantOverlayOptions.Action.Conversation,
        hold = AssistantOverlayOptions.Action.entries.firstOrNull { it.name == this[assistantHoldKey] } ?: AssistantOverlayOptions.Action.Chat,
        openControlsOnStart = this[assistantOpenControlsKey] ?: true,
        textOnStart = AssistantOverlayOptions.TextOnStart.entries.firstOrNull { it.name == this[assistantTextOnStartKey] }
            ?: AssistantOverlayOptions.TextOnStart.WithControls,
        orientation = AssistantOverlayOptions.Orientation.entries.firstOrNull { it.name == this[assistantControlsOrientationKey] }
            ?: AssistantOverlayOptions.Orientation.Horizontal,
    )

    override fun getAssistantChatFlow(): Flow<AssistantChat?> = store.data.map { prefs ->
        val sessionId = prefs[assistantChatSessionKey] ?: return@map null
        val roomId = prefs[assistantChatRoomKey] ?: return@map null
        runCatching {
            AssistantChat(
                sessionId = SessionId(sessionId),
                roomId = RoomId(roomId),
                voiceEnabled = prefs[assistantVoiceEnabledKey] == true,
                toolCapabilities = prefs[assistantToolCapabilitiesKey].orEmpty(),
                wakeWordWhileLocked = prefs[assistantWakeWordWhileLockedKey] == true,
                mapsNavigationHistoryEnabled = prefs[assistantMapsNavigationHistoryKey] == true,
                toolDefaultAppAliases = prefs[assistantToolDefaultsKey].orEmpty().mapNotNull { encoded ->
                    val split = encoded.indexOf('=')
                    if (split in 1 until encoded.lastIndex) encoded.take(split) to encoded.substring(split + 1) else null
                }.toMap(),
                toolApps = prefs[assistantToolAppsKey].orEmpty().mapNotNull { stored ->
                    val parts = stored.split('|')
                    if (parts.size != 3) return@mapNotNull null
                    val (category, alias, packageName) = parts
                    val prefix = "$category|$alias|"
                    val actions = prefs[assistantToolAppActionsKey].orEmpty().filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.toSet()
                    category to AssistantToolApp(alias, packageName, actions, "$category|$alias" !in prefs[assistantDisabledToolAppsKey].orEmpty())
                }.groupBy({ it.first }, { it.second }),
                toolCalendarIds = prefs[assistantToolCalendarsKey].orEmpty().mapNotNull(String::toLongOrNull).filter { it > 0 }.toSet(),
                goEChargerSerials = prefs.goEChargerSerials(),
                networkAccessEnabled = prefs[assistantNetworkAccessEnabledKey],
                networkNodeEnabled = prefs[assistantNetworkNodeEnabledKey] == true,
                toolboxEnabled = prefs[assistantToolboxEnabledKey] ?: true,
                approvedWifiAccessPoints = prefs.approvedAccessPoints(),
                deviceWifiGrants = prefs.wifiGrants(),
            )
        }.getOrNull()
    }.distinctUntilChanged()

    override fun getAndroidAssistantChatFlow(): Flow<AssistantChat?> = store.data.map { it.androidAssistantChat() }.distinctUntilChanged()

    private fun Preferences.androidAssistantChat(): AssistantChat? {
        val migrated = this[androidAssistantSelectionSetKey] == true
        val session = this[if (migrated) androidAssistantSessionKey else assistantChatSessionKey] ?: return null
        val room = this[if (migrated) androidAssistantRoomKey else assistantChatRoomKey] ?: return null
        return runCatching {
            AssistantChat(
                sessionId = SessionId(session),
                roomId = RoomId(room),
                voiceEnabled = this[if (migrated) androidAssistantVoiceEnabledKey else assistantVoiceEnabledKey] == true,
                wakeWordWhileLocked = this[if (migrated) androidAssistantWakeWhileLockedKey else assistantWakeWordWhileLockedKey] == true,
                confirmedAssistantUserId = this[androidAssistantUserKey],
                confirmedAssistantDeviceId = this[androidAssistantDeviceKey],
            )
        }.getOrNull()
    }

    override suspend fun setAndroidAssistantChat(chat: AssistantChat?) {
        store.edit { prefs ->
            val previous = prefs.androidAssistantChat()?.takeIf {
                chat != null && chat.hasSameTargetAs(it) &&
                    (chat.hasSameConfirmedAssistantAs(it) || it.confirmedAssistantUserId == null && it.confirmedAssistantDeviceId == null)
            }
            prefs[androidAssistantSelectionSetKey] = true
            if (chat == null) {
                prefs.remove(androidAssistantSessionKey)
                prefs.remove(androidAssistantRoomKey)
                prefs.remove(androidAssistantUserKey)
                prefs.remove(androidAssistantDeviceKey)
                prefs.remove(androidAssistantVoiceEnabledKey)
                prefs.remove(androidAssistantWakeWhileLockedKey)
            } else {
                prefs[androidAssistantSessionKey] = chat.sessionId.value
                prefs[androidAssistantRoomKey] = chat.roomId.value
                prefs[androidAssistantUserKey] = requireNotNull(chat.confirmedAssistantUserId)
                prefs[androidAssistantDeviceKey] = requireNotNull(chat.confirmedAssistantDeviceId)
                prefs[androidAssistantVoiceEnabledKey] = previous?.voiceEnabled == true
                prefs[androidAssistantWakeWhileLockedKey] = previous?.wakeWordWhileLocked == true
            }
        }
    }

    override suspend fun setAndroidAssistantDirectVoice(chat: AssistantChat, enabled: Boolean) {
        store.edit { prefs ->
            val selected = prefs.androidAssistantChat()
            if (selected?.hasSameConfirmedAssistantAs(chat) == true) {
                prefs[androidAssistantVoiceEnabledKey] = enabled
                if (!enabled) prefs.remove(androidAssistantWakeWhileLockedKey)
            }
        }
    }

    override suspend fun setAndroidAssistantWakeWhileLocked(chat: AssistantChat, enabled: Boolean) {
        store.edit { prefs ->
            val selected = prefs.androidAssistantChat()
            if (selected?.hasSameConfirmedAssistantAs(chat) == true && selected.voiceEnabled) {
                prefs[androidAssistantWakeWhileLockedKey] = enabled
            }
        }
    }

    override suspend fun setAssistantChatEnabled(chat: AssistantChat, enabled: Boolean) {
        store.edit { prefs ->
            val sameTarget = prefs.matchesAssistantChat(chat)
            if (enabled != sameTarget && prefs[androidAssistantSelectionSetKey] != true) {
                val legacySelection = prefs.androidAssistantChat()
                prefs[androidAssistantSelectionSetKey] = true
                legacySelection?.let { legacy ->
                    prefs[androidAssistantSessionKey] = legacy.sessionId.value
                    prefs[androidAssistantRoomKey] = legacy.roomId.value
                    prefs[androidAssistantVoiceEnabledKey] = legacy.voiceEnabled
                    prefs[androidAssistantWakeWhileLockedKey] = legacy.wakeWordWhileLocked
                }
            }
            if (enabled) {
                if (!sameTarget) {
                    prefs.remove(assistantToolboxEnabledKey)
                    prefs.remove(assistantVoiceEnabledKey)
                    prefs.remove(assistantToolCapabilitiesKey)
                    prefs.remove(assistantWakeWordWhileLockedKey)
                    prefs.remove(assistantMapsNavigationHistoryKey)
                    prefs.remove(assistantToolDefaultsKey)
                    prefs.remove(assistantToolAppsKey)
                    prefs.remove(assistantToolAppActionsKey)
                    prefs.remove(assistantDisabledToolAppsKey)
                    prefs.remove(assistantToolCalendarsKey)
                    prefs.remove(assistantGoEChargerKey)
                    prefs.remove(assistantGoEChargersKey)
                    prefs.remove(assistantNetworkAccessEnabledKey)
                    prefs.remove(assistantNetworkNodeEnabledKey)
                    prefs.remove(assistantWifiGrantsKey)
                    prefs.remove(assistantWifiAccessPointsKey)
                    prefs.remove(assistantWifiAccessPointBandsKey)
                }
                prefs[assistantChatSessionKey] = chat.sessionId.value
                prefs[assistantChatRoomKey] = chat.roomId.value
            } else if (sameTarget) {
                prefs.remove(assistantToolboxEnabledKey)
                prefs.remove(assistantChatSessionKey)
                prefs.remove(assistantChatRoomKey)
                prefs.remove(assistantVoiceEnabledKey)
                prefs.remove(assistantToolCapabilitiesKey)
                prefs.remove(assistantWakeWordWhileLockedKey)
                prefs.remove(assistantMapsNavigationHistoryKey)
                prefs.remove(assistantToolDefaultsKey)
                prefs.remove(assistantToolAppsKey)
                prefs.remove(assistantToolAppActionsKey)
                prefs.remove(assistantDisabledToolAppsKey)
                prefs.remove(assistantToolCalendarsKey)
                prefs.remove(assistantGoEChargerKey)
                prefs.remove(assistantGoEChargersKey)
                prefs.remove(assistantNetworkAccessEnabledKey)
                prefs.remove(assistantNetworkNodeEnabledKey)
                prefs.remove(assistantWifiGrantsKey)
                prefs.remove(assistantWifiAccessPointsKey)
                prefs.remove(assistantWifiAccessPointBandsKey)
            }
        }
    }

    override suspend fun setAssistantVoiceEnabled(chat: AssistantChat, enabled: Boolean) {
        store.edit { prefs ->
            if (prefs.matchesAssistantChat(chat)) {
                prefs[assistantVoiceEnabledKey] = enabled
                if (!enabled) {
                    prefs.remove(assistantWakeWordWhileLockedKey)
                    prefs.remove(assistantMapsNavigationHistoryKey)
                }
            }
        }
    }

    override suspend fun setAssistantWakeWordWhileLocked(chat: AssistantChat, enabled: Boolean) {
        store.edit { prefs ->
            if (prefs.matchesAssistantChat(chat) && prefs[assistantVoiceEnabledKey] == true) {
                prefs[assistantWakeWordWhileLockedKey] = enabled
            }
        }
    }

    override suspend fun setAssistantToolboxEnabled(chat: AssistantChat, enabled: Boolean) {
        store.edit { prefs ->
            if (prefs.matchesAssistantChat(chat)) prefs[assistantToolboxEnabledKey] = enabled
        }
    }

    override suspend fun setAssistantToolEnabled(chat: AssistantChat, capability: String, enabled: Boolean) {
        store.edit { prefs ->
            if (prefs.matchesAssistantChat(chat)) {
                val current = prefs[assistantToolCapabilitiesKey].orEmpty()
                prefs[assistantToolCapabilitiesKey] = if (enabled) current + capability else current - capability
            }
        }
    }

    override suspend fun setAssistantMapsNavigationHistoryEnabled(chat: AssistantChat, enabled: Boolean) {
        store.edit { prefs ->
            if (prefs.matchesAssistantChat(chat) && prefs[assistantToolboxEnabledKey] != false) {
                prefs[assistantMapsNavigationHistoryKey] = enabled
            }
        }
    }

    override suspend fun setAssistantToolDefaultApp(chat: AssistantChat, category: String, alias: String?) {
        requireSettingToken(category)
        alias?.let(::requireSettingToken)
        store.edit { prefs ->
            if (!prefs.matchesAssistantChat(chat)) return@edit
            if (alias != null && prefs[assistantToolAppsKey].orEmpty().none { it.startsWith("$category|$alias|") }) return@edit
            val remaining = prefs[assistantToolDefaultsKey].orEmpty().filterNot { it.startsWith("$category=") }.toSet()
            prefs[assistantToolDefaultsKey] = if (alias == null) remaining else remaining + "$category=$alias"
        }
    }

    override suspend fun setAssistantToolApp(chat: AssistantChat, category: String, app: AssistantToolApp, enabled: Boolean) {
        listOf(category, app.alias, app.packageName).forEach(::requireSettingToken)
        store.edit { prefs ->
            if (!prefs.matchesAssistantChat(chat)) return@edit
            val apps = prefs[assistantToolAppsKey].orEmpty()
            val prefix = "$category|${app.alias}|"
            val entry = prefix + app.packageName
            val disabled = prefs[assistantDisabledToolAppsKey].orEmpty()
            val disabledEntry = "$category|${app.alias}"
            if (enabled && entry !in apps) {
                if (apps.any { it.startsWith(prefix) || it.startsWith("$category|") && it.endsWith("|${app.packageName}") }) return@edit
                prefs[assistantToolAppsKey] = apps + entry
            }
            if (enabled) prefs[assistantDisabledToolAppsKey] = disabled - disabledEntry
            else if (entry in apps) prefs[assistantDisabledToolAppsKey] = disabled + disabledEntry
        }
    }

    override suspend fun setAssistantToolAppAction(chat: AssistantChat, category: String, alias: String, command: String, enabled: Boolean) {
        listOf(category, alias, command).forEach(::requireSettingToken)
        store.edit { prefs ->
            val prefix = "$category|$alias|"
            if (!prefs.matchesAssistantChat(chat) || prefs[assistantToolAppsKey].orEmpty().none { it.startsWith(prefix) }) return@edit
            val current = prefs[assistantToolAppActionsKey].orEmpty()
            prefs[assistantToolAppActionsKey] = if (enabled) current + (prefix + command) else current - (prefix + command)
        }
    }

    private fun requireSettingToken(value: String) = require(value.length in 1..250 && value.all { it.isLetterOrDigit() || it in "._-" })

    override suspend fun setAssistantToolCalendar(chat: AssistantChat, calendarId: Long, enabled: Boolean) {
        require(calendarId > 0)
        store.edit { prefs ->
            if (!prefs.matchesAssistantChat(chat)) return@edit
            val current = prefs[assistantToolCalendarsKey].orEmpty()
            prefs[assistantToolCalendarsKey] = if (enabled) current + calendarId.toString() else current - calendarId.toString()
        }
    }

    private fun Preferences.matchesAssistantChat(chat: AssistantChat): Boolean =
        this[assistantChatSessionKey] == chat.sessionId.value && this[assistantChatRoomKey] == chat.roomId.value

    private fun Preferences.goEChargerSerials(): Set<String> =
        (this[assistantGoEChargersKey] ?: setOfNotNull(this[assistantGoEChargerKey])).filterTo(mutableSetOf(), ::isGoEChargerSerial)

    private fun isGoEChargerSerial(serial: String) = serial.length == 6 && serial.all { it in '0'..'9' }

    private fun Preferences.approvedAccessPoints() = this[assistantWifiAccessPointsKey].orEmpty().mapNotNull { entry ->
        val separator = entry.indexOf('=')
        if (separator <= 0) null else entry.substring(0, separator) to entry.substring(separator + 1)
    }.toMap()

    private fun Preferences.wifiGrants(): Set<AssistantWifiGrant> {
        val serials = goEChargerSerials()
        val keys = approvedAccessPoints().keys
        val saved = this[assistantWifiGrantsKey]
        // Only a one-to-one legacy configuration has an unambiguous binding.
        if (saved == null) {
            val serial = serials.singleOrNull() ?: return emptySet()
            val key = keys.singleOrNull() ?: return emptySet()
            return setOf(AssistantWifiGrant.charger(serial, key))
        }
        return saved.mapNotNullTo(mutableSetOf()) { value ->
            val parts = value.split('|')
            if (parts.size == 3 && parts[0] == "go-e" && parts[1] in serials && parts[2] in keys) {
                AssistantWifiGrant.charger(parts[1], parts[2])
            } else null
        }
    }

    // Persist even an empty set before changing either list. Removing an entry
    // must never turn an ambiguous legacy configuration into a new permission.
    private fun MutablePreferences.saveGrants(grants: Collection<AssistantWifiGrant>) {
        this[assistantWifiGrantsKey] = grants.mapTo(mutableSetOf()) { "${it.provider}|${it.deviceKey}|${it.accessPointKey}" }
    }

    override suspend fun setAssistantWifiGrant(chat: AssistantChat, grant: AssistantWifiGrant, enabled: Boolean) {
        store.edit { prefs ->
            if (!prefs.matchesAssistantChat(chat)) return@edit
            if (grant.provider != "go-e" || grant.deviceKey !in prefs.goEChargerSerials() ||
                grant.accessPointKey !in prefs.approvedAccessPoints()
            ) return@edit
            val grants = prefs.wifiGrants()
            prefs.saveGrants(if (enabled) grants + grant else grants - grant)
        }
    }

    override suspend fun setAssistantGoECharger(chat: AssistantChat, serial: String, enabled: Boolean) {
        require(isGoEChargerSerial(serial))
        store.edit { prefs ->
            if (!prefs.matchesAssistantChat(chat)) return@edit
            prefs.saveGrants(prefs.wifiGrants().filterNot { !enabled && it.provider == "go-e" && it.deviceKey == serial })
            val serials = prefs.goEChargerSerials()
            prefs[assistantGoEChargersKey] = if (enabled) serials + serial else serials - serial
            prefs.remove(assistantGoEChargerKey)
        }
    }

    override suspend fun setAssistantNetworkAccessEnabled(chat: AssistantChat, enabled: Boolean) {
        store.edit { prefs ->
            if (prefs.matchesAssistantChat(chat)) prefs[assistantNetworkAccessEnabledKey] = enabled
        }
    }

    override suspend fun setAssistantNetworkNodeEnabled(chat: AssistantChat, enabled: Boolean) {
        store.edit { prefs ->
            if (prefs.matchesAssistantChat(chat)) prefs[assistantNetworkNodeEnabledKey] = enabled
        }
    }

    override suspend fun setAssistantWifiAccessPoint(chat: AssistantChat, key: String, label: String?) {
        require(key.length == 64 && key.all { it in '0'..'9' || it in 'a'..'f' })
        store.edit { prefs ->
            if (!prefs.matchesAssistantChat(chat)) return@edit
            prefs.saveGrants(prefs.wifiGrants().filterNot { label == null && it.accessPointKey == key })
            val entries = prefs[assistantWifiAccessPointsKey].orEmpty().filterNot { it.startsWith("$key=") }.toSet()
            prefs[assistantWifiAccessPointsKey] = if (label == null) entries else entries + "$key=$label"
            if (label == null) {
                prefs[assistantWifiAccessPointBandsKey] = prefs[assistantWifiAccessPointBandsKey].orEmpty()
                    .filterNot { it.startsWith("$key=") }.toSet()
            }
        }
    }

    override fun getAssistantWifiAccessPointBandsFlow(chat: AssistantChat): Flow<Map<String, AssistantWifiBand>> = store.data.map { prefs ->
        if (!prefs.matchesAssistantChat(chat)) return@map emptyMap()
        prefs[assistantWifiAccessPointBandsKey].orEmpty().mapNotNull { entry ->
            val key = entry.substringBefore('=')
            AssistantWifiBand.entries.find { it.storageValue == entry.substringAfter('=', missingDelimiterValue = "") }?.let { key to it }
        }.toMap()
    }.distinctUntilChanged()

    override suspend fun rememberAssistantWifiAccessPointBand(chat: AssistantChat, key: String, band: AssistantWifiBand) {
        store.edit { prefs ->
            if (!prefs.matchesAssistantChat(chat) || prefs[assistantWifiAccessPointsKey].orEmpty().none { it.startsWith("$key=") }) return@edit
            val entries = prefs[assistantWifiAccessPointBandsKey].orEmpty().filterNot { it.startsWith("$key=") }.toSet()
            prefs[assistantWifiAccessPointBandsKey] = entries + "$key=${band.storageValue}"
        }
    }

    override suspend fun setDeveloperModeEnabled(enabled: Boolean) {
        store.edit { prefs ->
            prefs[developerModeKey] = enabled
        }
    }

    override fun isDeveloperModeEnabledFlow(): Flow<Boolean> {
        return store.data.map { prefs ->
            // disabled by default on release and nightly, enabled by default on debug
            prefs[developerModeKey] ?: (buildMeta.buildType == BuildType.DEBUG)
        }
    }

    override suspend fun setCustomElementCallBaseUrl(string: String?) {
        store.edit { prefs ->
            if (string != null) {
                prefs[customElementCallBaseUrlKey] = string
            } else {
                prefs.remove(customElementCallBaseUrlKey)
            }
        }
    }

    override fun getCustomElementCallBaseUrlFlow(): Flow<String?> {
        return store.data.map { prefs ->
            prefs[customElementCallBaseUrlKey]
        }
    }

    override suspend fun setTheme(theme: String) {
        store.edit { prefs ->
            prefs[themeKey] = theme
        }
    }

    override fun getThemeFlow(): Flow<String?> {
        return store.data.map { prefs ->
            prefs[themeKey]
        }
    }

    override suspend fun setMessageTextSize(sizeSp: Int) {
        store.edit { prefs ->
            prefs[messageTextSizeKey] = sizeSp.coerceIn(MessageTextSize.range)
        }
    }

    override fun getMessageTextSizeFlow(): Flow<Int> {
        return store.data.map { prefs ->
            // Coerce on read too, so a value written by another version still lands in a size we can render.
            prefs[messageTextSizeKey]?.coerceIn(MessageTextSize.range) ?: MessageTextSize.DEFAULT
        }
    }

    override suspend fun setOtherAccountsExpanded(expanded: Boolean) {
        store.edit { prefs ->
            prefs[otherAccountsExpandedKey] = expanded
        }
    }

    override fun isOtherAccountsExpandedFlow(): Flow<Boolean> {
        return store.data.map { prefs ->
            prefs[otherAccountsExpandedKey] ?: true
        }
    }

    override suspend fun setLiveLocationMinimumDistanceInMetersUpdate(value: Int) {
        store.edit { prefs ->
            prefs[liveLocationMinimumDistanceUpdateKey] = value
        }
    }

    override fun getLiveLocationMinimumDistanceInMetersUpdateFlow(): Flow<Int> {
        return store.data.map { prefs ->
            prefs[liveLocationMinimumDistanceUpdateKey] ?: 10
        }
    }

    @Deprecated("Use MediaPreviewService instead. Kept only for migration.")
    override fun getHideInviteAvatarsFlow(): Flow<Boolean?> {
        return store.data.map { prefs ->
            prefs[hideInviteAvatarsKey]
        }
    }

    @Deprecated("Use MediaPreviewService instead. Kept only for migration.")
    override suspend fun setHideInviteAvatars(hide: Boolean?) {
        store.edit { prefs ->
            if (hide != null) {
                prefs[hideInviteAvatarsKey] = hide
            } else {
                prefs.remove(hideInviteAvatarsKey)
            }
        }
    }

    @Deprecated("Use MediaPreviewService instead. Kept only for migration.")
    override suspend fun setTimelineMediaPreviewValue(mediaPreviewValue: MediaPreviewValue?) {
        store.edit { prefs ->
            if (mediaPreviewValue != null) {
                prefs[timelineMediaPreviewValueKey] = mediaPreviewValue.name
            } else {
                prefs.remove(timelineMediaPreviewValueKey)
            }
        }
    }

    @Deprecated("Use MediaPreviewService instead. Kept only for migration.")
    override fun getTimelineMediaPreviewValueFlow(): Flow<MediaPreviewValue?> {
        return store.data.map { prefs ->
            prefs[timelineMediaPreviewValueKey]?.let { MediaPreviewValue.valueOf(it) }
        }
    }

    override suspend fun setTracingLogLevel(logLevel: LogLevel) {
        store.edit { prefs ->
            prefs[logLevelKey] = logLevel.name
        }
    }

    override fun getTracingLogLevelFlow(): Flow<LogLevel> {
        return store.data.map { prefs ->
            prefs[logLevelKey]?.let { LogLevel.valueOf(it) } ?: buildMeta.defaultLogLevel()
        }
    }

    override suspend fun setTracingLogPacks(targets: Set<TraceLogPack>) {
        val value = targets.joinToString(",") { it.key }
        store.edit { prefs ->
            prefs[traceLogPacksKey] = value
        }
    }

    override fun getTracingLogPacksFlow(): Flow<Set<TraceLogPack>> {
        return store.data.map { prefs ->
            prefs[traceLogPacksKey]
                ?.split(",")
                ?.mapNotNull { value -> TraceLogPack.entries.find { it.key == value } }
                ?.toSet()
                .orEmpty()
        }
    }

    override fun getHomeserverHistoryFlow(): Flow<List<String>> {
        return store.data.map { prefs -> prefs.readHomeserverHistory() }
    }

    override suspend fun addHomeserverToHistory(url: String) {
        val normalized = url.trim().lowercase()
        if (normalized.isEmpty()) return
        store.edit { prefs ->
            val updated = (listOf(normalized) + prefs.readHomeserverHistory().filter { it != normalized })
                .take(MAX_HOMESERVER_HISTORY_SIZE)
            prefs[homeserverHistoryKey] = updated.joinToString(HOMESERVER_HISTORY_DELIMITER)
        }
    }

    override fun getMessageSoundFlow(): Flow<NotificationSound> {
        return store.data.map { prefs -> NotificationSound.fromStored(prefs[messageSoundUriKey]) }
    }

    override suspend fun setMessageSoundAndIncrementVersion(sound: NotificationSound, title: String?): Int {
        var newVersion = 0
        store.edit { prefs ->
            val stored = sound.toStored()
            if (stored != null) {
                prefs[messageSoundUriKey] = stored
            } else {
                prefs.remove(messageSoundUriKey)
            }
            // Clear title on non-Custom so the picker doesn't show a stale label after a revert.
            if (sound is NotificationSound.Custom && !title.isNullOrBlank()) {
                prefs[messageSoundDisplayNameKey] = title
            } else {
                prefs.remove(messageSoundDisplayNameKey)
            }
            newVersion = (prefs[messageSoundChannelVersionKey] ?: 0) + 1
            prefs[messageSoundChannelVersionKey] = newVersion
        }
        return newVersion
    }

    override fun getMessageSoundDisplayNameFlow(): Flow<String?> {
        return store.data.map { prefs -> prefs[messageSoundDisplayNameKey] }
    }

    override fun getCallRingtoneFlow(): Flow<NotificationSound> {
        return store.data.map { prefs -> NotificationSound.fromStored(prefs[callRingtoneUriKey]) }
    }

    override suspend fun setCallRingtoneAndIncrementVersion(sound: NotificationSound, title: String?): Int {
        var newVersion = 0
        store.edit { prefs ->
            val stored = sound.toStored()
            if (stored != null) {
                prefs[callRingtoneUriKey] = stored
            } else {
                prefs.remove(callRingtoneUriKey)
            }
            if (sound is NotificationSound.Custom && !title.isNullOrBlank()) {
                prefs[callRingtoneDisplayNameKey] = title
            } else {
                prefs.remove(callRingtoneDisplayNameKey)
            }
            newVersion = (prefs[callRingtoneChannelVersionKey] ?: 0) + 1
            prefs[callRingtoneChannelVersionKey] = newVersion
        }
        return newVersion
    }

    override fun getCallRingtoneDisplayNameFlow(): Flow<String?> {
        return store.data.map { prefs -> prefs[callRingtoneDisplayNameKey] }
    }

    override suspend fun getNotificationSoundChannelConfig(): NotificationSoundChannelConfig {
        val prefs = store.data.first()
        return NotificationSoundChannelConfig(
            messageSound = NotificationSound.fromStored(prefs[messageSoundUriKey]),
            messageSoundVersion = prefs[messageSoundChannelVersionKey] ?: 0,
            messageSoundDisplayName = prefs[messageSoundDisplayNameKey],
            callRingtone = NotificationSound.fromStored(prefs[callRingtoneUriKey]),
            callRingtoneVersion = prefs[callRingtoneChannelVersionKey] ?: 0,
            callRingtoneDisplayName = prefs[callRingtoneDisplayNameKey],
        )
    }

    override suspend fun reset() {
        store.edit { it.clear() }
    }
}

private fun Preferences.readHomeserverHistory(): List<String> {
    return this[homeserverHistoryKey]
        ?.split(HOMESERVER_HISTORY_DELIMITER)
        ?.filter { it.isNotEmpty() }
        .orEmpty()
}

private fun BuildMeta.defaultLogLevel(): LogLevel {
    return when (buildType) {
        BuildType.DEBUG -> LogLevel.TRACE
        BuildType.NIGHTLY -> LogLevel.DEBUG
        BuildType.RELEASE -> LogLevel.INFO
    }
}

/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2023-2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.preferences.test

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
import io.element.android.libraries.preferences.api.store.NotificationSoundChannelConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

class InMemoryAppPreferencesStore(
    isDeveloperModeEnabled: Boolean = false,
    isOtherAccountsExpanded: Boolean = true,
    customElementCallBaseUrl: String? = null,
    hideInviteAvatars: Boolean? = null,
    timelineMediaPreviewValue: MediaPreviewValue? = null,
    theme: String? = null,
    messageTextSize: Int = MessageTextSize.DEFAULT,
    liveLocationMinimumDistanceUpdate: Int = 10,
    logLevel: LogLevel = LogLevel.INFO,
    traceLogPacks: Set<TraceLogPack> = emptySet(),
    homeserverHistory: List<String> = emptyList(),
    messageSound: NotificationSound = NotificationSound.SystemDefault,
    messageSoundChannelVersion: Int = 0,
    messageSoundDisplayName: String? = null,
    callRingtone: NotificationSound = NotificationSound.SystemDefault,
    callRingtoneChannelVersion: Int = 0,
    callRingtoneDisplayName: String? = null,
) : AppPreferencesStore {
    private val assistantChat = MutableStateFlow<AssistantChat?>(null)
    private val assistantWifiBands = MutableStateFlow<Map<String, AssistantWifiBand>>(emptyMap())
    private val assistantWakeWord = MutableStateFlow(false)
    private val assistantOverlayTransparency = MutableStateFlow(0)
    private val assistantVoiceOptions = MutableStateFlow(AssistantVoiceOptions())
    private val isDeveloperModeEnabled = MutableStateFlow(isDeveloperModeEnabled)
    private val isOtherAccountsExpanded = MutableStateFlow(isOtherAccountsExpanded)
    private val customElementCallBaseUrl = MutableStateFlow(customElementCallBaseUrl)
    private val theme = MutableStateFlow(theme)
    private val messageTextSize = MutableStateFlow(messageTextSize)
    private val liveLocationMinimumDistanceUpdate = MutableStateFlow(liveLocationMinimumDistanceUpdate)
    private val logLevel = MutableStateFlow(logLevel)
    private val tracingLogPacks = MutableStateFlow(traceLogPacks)
    private val homeserverHistory = MutableStateFlow(homeserverHistory)
    private val hideInviteAvatars = MutableStateFlow(hideInviteAvatars)
    private val timelineMediaPreviewValue = MutableStateFlow(timelineMediaPreviewValue)
    private val messageSound = MutableStateFlow(messageSound)
    private val messageSoundChannelVersion = MutableStateFlow(messageSoundChannelVersion)
    private val messageSoundDisplayName = MutableStateFlow(messageSoundDisplayName)
    private val callRingtone = MutableStateFlow(callRingtone)
    private val callRingtoneChannelVersion = MutableStateFlow(callRingtoneChannelVersion)
    private val callRingtoneDisplayName = MutableStateFlow(callRingtoneDisplayName)

    override fun getAssistantChatFlow(): Flow<AssistantChat?> = assistantChat

    override fun getAssistantWakeWordEnabledFlow(): Flow<Boolean> = assistantWakeWord

    override suspend fun setAssistantWakeWordEnabled(enabled: Boolean) {
        assistantWakeWord.value = enabled
    }

    override fun getAssistantOverlayTransparencyFlow(): Flow<Int> = assistantOverlayTransparency

    override suspend fun setAssistantOverlayTransparency(percent: Int) {
        assistantOverlayTransparency.value = percent.coerceIn(0, 60)
    }

    override fun getAssistantVoiceOptionsFlow(): Flow<AssistantVoiceOptions> = assistantVoiceOptions

    override suspend fun setAssistantOverlayFontSize(percent: Int) {
        assistantVoiceOptions.update { it.copy(fontPercent = percent).normalised() }
    }

    override suspend fun setAssistantSpeechTimeout(seconds: Int) {
        assistantVoiceOptions.update { it.copy(speechTimeoutSeconds = seconds).normalised() }
    }

    override suspend fun updateAssistantOverlayOptions(update: (AssistantOverlayOptions) -> AssistantOverlayOptions) {
        assistantVoiceOptions.update { it.copy(overlay = update(it.overlay)) }
    }

    private val androidAssistantSelection = MutableStateFlow<AssistantChat?>(null)
    private val androidAssistantSelectionSet = MutableStateFlow(false)

    override fun getAndroidAssistantChatFlow(): Flow<AssistantChat?> =
        combine(assistantChat, androidAssistantSelection, androidAssistantSelectionSet) { legacy, selected, migrated ->
            if (migrated) selected else legacy
        }

    override suspend fun setAndroidAssistantChat(chat: AssistantChat?) {
        val previous = (if (androidAssistantSelectionSet.value) androidAssistantSelection.value else assistantChat.value)
            ?.takeIf {
                chat != null && chat.hasSameTargetAs(it) &&
                    (chat.hasSameConfirmedAssistantAs(it) || it.confirmedAssistantUserId == null && it.confirmedAssistantDeviceId == null)
            }
        androidAssistantSelection.value = chat?.copy(
            voiceEnabled = previous?.voiceEnabled == true,
            wakeWordWhileLocked = previous?.wakeWordWhileLocked == true,
        )
        androidAssistantSelectionSet.value = true
    }

    override suspend fun setAndroidAssistantDirectVoice(chat: AssistantChat, enabled: Boolean) {
        androidAssistantSelection.update { current ->
            if (current?.hasSameConfirmedAssistantAs(chat) == true) {
                current.copy(voiceEnabled = enabled, wakeWordWhileLocked = enabled && current.wakeWordWhileLocked)
            } else current
        }
    }

    override suspend fun setAndroidAssistantWakeWhileLocked(chat: AssistantChat, enabled: Boolean) {
        androidAssistantSelection.update { current ->
            if (current?.hasSameConfirmedAssistantAs(chat) == true && current.voiceEnabled) {
                current.copy(wakeWordWhileLocked = enabled)
            } else current
        }
    }

    override suspend fun setAssistantChatEnabled(chat: AssistantChat, enabled: Boolean) {
        if (enabled != (assistantChat.value?.hasSameTargetAs(chat) == true)) {
            if (!androidAssistantSelectionSet.value) {
                androidAssistantSelection.value = assistantChat.value
                androidAssistantSelectionSet.value = true
            }
            assistantWifiBands.value = emptyMap()
        }
        assistantChat.update { current ->
            val sameTarget = current?.hasSameTargetAs(chat) == true
            when {
                enabled && !sameTarget -> AssistantChat(chat.sessionId, chat.roomId)
                !enabled && sameTarget -> null
                else -> current
            }
        }
    }

    override suspend fun setAssistantVoiceEnabled(chat: AssistantChat, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) == true) {
                current.copy(
                    voiceEnabled = enabled,
                    wakeWordWhileLocked = enabled && current.wakeWordWhileLocked,
                    mapsNavigationHistoryEnabled = enabled && current.mapsNavigationHistoryEnabled,
                )
            } else {
                current
            }
        }
    }

    override suspend fun setAssistantWakeWordWhileLocked(chat: AssistantChat, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) == true && current.voiceEnabled) current.copy(wakeWordWhileLocked = enabled) else current
        }
    }

    override suspend fun setAssistantToolboxEnabled(chat: AssistantChat, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) == true) current.copy(toolboxEnabled = enabled) else current
        }
    }

    override suspend fun setAssistantToolEnabled(chat: AssistantChat, capability: String, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) == true) {
                current.copy(toolCapabilities = if (enabled) current.toolCapabilities + capability else current.toolCapabilities - capability)
            } else {
                current
            }
        }
    }

    override suspend fun setAssistantMapsNavigationHistoryEnabled(chat: AssistantChat, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) == true && current.toolboxEnabled) {
                current.copy(mapsNavigationHistoryEnabled = enabled)
            } else {
                current
            }
        }
    }

    override suspend fun setAssistantToolDefaultApp(chat: AssistantChat, category: String, alias: String?) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) != true) current else current.copy(
                toolDefaultAppAliases = if (alias == null) current.toolDefaultAppAliases - category else current.toolDefaultAppAliases + (category to alias),
            )
        }
    }

    override suspend fun setAssistantToolApp(chat: AssistantChat, category: String, app: AssistantToolApp, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) != true) return@update current
            val previous = current.toolApps[category].orEmpty()
            val known = previous.firstOrNull { it.alias == app.alias && it.packageName == app.packageName }
            val apps = if (known != null) previous.map { if (it == known) it.copy(enabled = enabled) else it }
            else if (enabled && previous.none { it.alias == app.alias || it.packageName == app.packageName }) previous + app.copy(commands = emptySet())
            else previous
            current.copy(toolApps = current.toolApps + (category to apps))
        }
    }

    override suspend fun setAssistantToolAppAction(chat: AssistantChat, category: String, alias: String, command: String, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) != true) return@update current
            val apps = current.toolApps[category].orEmpty().map { app ->
                if (app.alias == alias) app.copy(commands = if (enabled) app.commands + command else app.commands - command) else app
            }
            current.copy(toolApps = current.toolApps + (category to apps))
        }
    }

    override suspend fun setAssistantToolCalendar(chat: AssistantChat, calendarId: Long, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) != true) current else current.copy(
                toolCalendarIds = if (enabled) current.toolCalendarIds + calendarId else current.toolCalendarIds - calendarId,
            )
        }
    }

    override suspend fun setDeveloperModeEnabled(enabled: Boolean) {
        isDeveloperModeEnabled.value = enabled
    }

    override suspend fun setAssistantWifiGrant(chat: AssistantChat, grant: AssistantWifiGrant, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) != true || grant.provider != "go-e" ||
                grant.deviceKey !in current.goEChargerSerials || grant.accessPointKey !in current.approvedWifiAccessPoints
            ) current else current.copy(
                deviceWifiGrants = if (enabled) current.deviceWifiGrants + grant else current.deviceWifiGrants - grant,
            )
        }
    }

    override suspend fun setAssistantGoECharger(chat: AssistantChat, serial: String, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) != true) current else current.copy(
                deviceWifiGrants = current.deviceWifiGrants.filterNot { !enabled && it.provider == "go-e" && it.deviceKey == serial }.toSet(),
                goEChargerSerials = if (enabled) current.goEChargerSerials + serial else current.goEChargerSerials - serial,
            )
        }
    }

    override suspend fun setAssistantNetworkAccessEnabled(chat: AssistantChat, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) == true) current.copy(networkAccessEnabled = enabled) else current
        }
    }

    override suspend fun setAssistantNetworkNodeEnabled(chat: AssistantChat, enabled: Boolean) {
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) == true) current.copy(networkNodeEnabled = enabled) else current
        }
    }

    override suspend fun setAssistantWifiAccessPoint(chat: AssistantChat, key: String, label: String?) {
        if (label == null && assistantChat.value?.hasSameTargetAs(chat) == true) assistantWifiBands.update { it - key }
        assistantChat.update { current ->
            if (current?.hasSameTargetAs(chat) != true) current else current.copy(
                deviceWifiGrants = current.deviceWifiGrants.filterNot { label == null && it.accessPointKey == key }.toSet(),
                approvedWifiAccessPoints = if (label == null) current.approvedWifiAccessPoints - key else current.approvedWifiAccessPoints + (key to label),
            )
        }
    }

    override fun getAssistantWifiAccessPointBandsFlow(chat: AssistantChat) = combine(assistantChat, assistantWifiBands) { current, bands ->
        if (current?.hasSameTargetAs(chat) == true) bands.filterKeys { it in current.approvedWifiAccessPoints } else emptyMap()
    }

    override suspend fun rememberAssistantWifiAccessPointBand(chat: AssistantChat, key: String, band: AssistantWifiBand) {
        val current = assistantChat.value
        if (current?.hasSameTargetAs(chat) == true && key in current.approvedWifiAccessPoints) assistantWifiBands.update { it + (key to band) }
    }

    override fun isDeveloperModeEnabledFlow(): Flow<Boolean> {
        return isDeveloperModeEnabled
    }

    override suspend fun setOtherAccountsExpanded(expanded: Boolean) {
        isOtherAccountsExpanded.value = expanded
    }

    override fun isOtherAccountsExpandedFlow(): Flow<Boolean> {
        return isOtherAccountsExpanded
    }

    override suspend fun setCustomElementCallBaseUrl(string: String?) {
        customElementCallBaseUrl.tryEmit(string)
    }

    override fun getCustomElementCallBaseUrlFlow(): Flow<String?> {
        return customElementCallBaseUrl
    }

    override suspend fun setTheme(theme: String) {
        this.theme.value = theme
    }

    override fun getThemeFlow(): Flow<String?> {
        return theme
    }

    override suspend fun setMessageTextSize(sizeSp: Int) {
        messageTextSize.value = sizeSp
    }

    override fun getMessageTextSizeFlow(): Flow<Int> {
        return messageTextSize
    }

    override suspend fun setLiveLocationMinimumDistanceInMetersUpdate(value: Int) {
        liveLocationMinimumDistanceUpdate.value = value
    }

    override fun getLiveLocationMinimumDistanceInMetersUpdateFlow(): Flow<Int> {
        return liveLocationMinimumDistanceUpdate
    }

    @Deprecated("Use MediaPreviewService instead. Kept only for migration.")
    override fun getHideInviteAvatarsFlow(): Flow<Boolean?> {
        return hideInviteAvatars
    }

    @Deprecated("Use MediaPreviewService instead. Kept only for migration.")
    override fun getTimelineMediaPreviewValueFlow(): Flow<MediaPreviewValue?> {
        return timelineMediaPreviewValue
    }

    @Deprecated("Use MediaPreviewService instead. Kept only for migration.")
    override suspend fun setHideInviteAvatars(hide: Boolean?) {
        hideInviteAvatars.value = hide
    }

    @Deprecated("Use MediaPreviewService instead. Kept only for migration.")
    override suspend fun setTimelineMediaPreviewValue(mediaPreviewValue: MediaPreviewValue?) {
        timelineMediaPreviewValue.value = mediaPreviewValue
    }

    override suspend fun setTracingLogLevel(logLevel: LogLevel) {
        this.logLevel.value = logLevel
    }

    override fun getTracingLogLevelFlow(): Flow<LogLevel> {
        return logLevel
    }

    override suspend fun setTracingLogPacks(targets: Set<TraceLogPack>) {
        tracingLogPacks.value = targets
    }

    override fun getTracingLogPacksFlow(): Flow<Set<TraceLogPack>> {
        return tracingLogPacks
    }

    override fun getHomeserverHistoryFlow(): Flow<List<String>> {
        return homeserverHistory
    }

    override suspend fun addHomeserverToHistory(url: String) {
        val normalized = url.trim().lowercase()
        if (normalized.isEmpty()) return
        homeserverHistory.update { current ->
            (listOf(normalized) + current.filter { it != normalized }).take(10)
        }
    }

    override fun getMessageSoundFlow(): Flow<NotificationSound> {
        return messageSound
    }

    override suspend fun setMessageSoundAndIncrementVersion(sound: NotificationSound, title: String?): Int {
        messageSound.value = sound
        messageSoundDisplayName.value = if (sound is NotificationSound.Custom && !title.isNullOrBlank()) title else null
        return messageSoundChannelVersion.updateAndGet { it + 1 }
    }

    override fun getMessageSoundDisplayNameFlow(): Flow<String?> {
        return messageSoundDisplayName
    }

    override fun getCallRingtoneFlow(): Flow<NotificationSound> {
        return callRingtone
    }

    override suspend fun setCallRingtoneAndIncrementVersion(sound: NotificationSound, title: String?): Int {
        callRingtone.value = sound
        callRingtoneDisplayName.value = if (sound is NotificationSound.Custom && !title.isNullOrBlank()) title else null
        return callRingtoneChannelVersion.updateAndGet { it + 1 }
    }

    override fun getCallRingtoneDisplayNameFlow(): Flow<String?> {
        return callRingtoneDisplayName
    }

    override suspend fun getNotificationSoundChannelConfig(): NotificationSoundChannelConfig {
        return NotificationSoundChannelConfig(
            messageSound = messageSound.value,
            messageSoundVersion = messageSoundChannelVersion.value,
            messageSoundDisplayName = messageSoundDisplayName.value,
            callRingtone = callRingtone.value,
            callRingtoneVersion = callRingtoneChannelVersion.value,
            callRingtoneDisplayName = callRingtoneDisplayName.value,
        )
    }

    override suspend fun reset() {
        assistantWakeWord.value = false
        assistantOverlayTransparency.value = 0
        assistantVoiceOptions.value = AssistantVoiceOptions()
        assistantChat.value = null
        assistantWifiBands.value = emptyMap()
    }
}

/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.preferences.impl.store

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.core.meta.BuildMeta
import io.element.android.libraries.core.meta.BuildType
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantWifiGrant
import io.element.android.libraries.preferences.api.store.AssistantToolApp
import io.element.android.libraries.preferences.api.store.AssistantVoiceOptions
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions
import io.element.android.libraries.preferences.api.store.AssistantWifiBand
import io.element.android.libraries.preferences.api.store.PreferenceDataStoreFactory
import io.element.android.libraries.preferences.api.store.MessageTextSize
import io.element.android.libraries.preferences.test.FakePreferenceDataStoreFactory
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DefaultAppPreferencesStoreTest : RobolectricTest() {
    private val buildMeta = BuildMeta(
        buildType = BuildType.DEBUG,
        isDebuggable = true,
        applicationName = "Element X",
        productionApplicationName = "Element",
        desktopApplicationName = "Element Desktop",
        applicationId = "io.element.android",
        isEnterpriseBuild = false,
        lowPrivacyLoggingEnabled = false,
        versionName = "1.0.0",
        versionCode = 1,
        gitRevision = "test",
        gitBranchName = "test",
        flavorDescription = "test",
        flavorShortDescription = "test",
    )

    @Test
    fun `access point permissions belong to the selected device and survive a new reader`() = runTest {
        val data = FakePreferenceDataStoreFactory().create("network")
        val factory = object : PreferenceDataStoreFactory { override fun create(name: String) = data }
        val store = DefaultAppPreferencesStore(buildMeta, factory)
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!first:example.org"))
        val other = chat.copy(roomId = RoomId("!other:example.org"))
        val home = AssistantWifiGrant.charger("000123", "a".repeat(64))
        val away = AssistantWifiGrant.charger("000124", "b".repeat(64))
        suspend fun grants() = DefaultAppPreferencesStore(buildMeta, factory).getAssistantChatFlow().first()!!.deviceWifiGrants
        store.setAssistantChatEnabled(chat, true)
        for (pair in listOf(home, away)) {
            store.setAssistantWifiGrant(chat, pair, true)
            store.setAssistantGoECharger(chat, pair.deviceKey, true)
            store.setAssistantWifiAccessPoint(chat, pair.accessPointKey, "Mesh")
        }
        store.setAssistantWifiGrant(other, home, true)
        store.setAssistantWifiGrant(chat, away.copy(provider = "other"), true)
        assertThat(grants()).isEmpty()
        store.setAssistantWifiGrant(chat, home, true)
        store.setAssistantWifiGrant(chat, away, true)
        assertThat(grants()).containsExactly(home, away)
        val mesh = home.copy(accessPointKey = away.accessPointKey)
        store.setAssistantWifiGrant(chat, mesh, true)
        assertThat(grants()).containsExactly(home, away, mesh)
        store.setAssistantWifiGrant(chat, home, false)
        assertThat(grants()).containsExactly(away, mesh)
        store.setAssistantGoECharger(chat, home.deviceKey, false)
        store.setAssistantGoECharger(chat, home.deviceKey, true)
        assertThat(grants()).containsExactly(away)
        store.setAssistantWifiAccessPoint(chat, away.accessPointKey, null)
        store.setAssistantWifiAccessPoint(chat, away.accessPointKey, "Mesh")
        assertThat(grants()).isEmpty()
        store.setAssistantWifiGrant(chat, home, true)
        store.setAssistantChatEnabled(other, true)
        assertThat(grants()).isEmpty()
        store.setAssistantChatEnabled(chat, true)
        store.setAssistantGoECharger(chat, home.deviceKey, true)
        store.setAssistantWifiAccessPoint(chat, home.accessPointKey, "Mesh")
        assertThat(grants()).isEmpty()
    }

    @Test
    fun `only an unambiguous legacy pair migrates and an empty decision stays empty`() = runTest {
        val data = FakePreferenceDataStoreFactory().create("legacy")
        val store = DefaultAppPreferencesStore(buildMeta, object : PreferenceDataStoreFactory { override fun create(name: String) = data })
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!first:example.org"))
        val home = AssistantWifiGrant.charger("000123", "a".repeat(64))
        val second = "b".repeat(64)
        val points = stringSetPreferencesKey("assistantWifiAccessPoints")
        suspend fun read() = store.getAssistantChatFlow().first()!!
        store.setAssistantChatEnabled(chat, true)
        data.edit {
            it[stringPreferencesKey("assistantGoECharger")] = home.deviceKey
            it[points] = setOf("${home.accessPointKey}=Mesh")
        }
        assertThat(read().deviceWifiGrants).containsExactly(home)
        store.setAssistantWifiAccessPoint(chat, second, "Mesh")
        assertThat(read().deviceWifiGrants).containsExactly(home)
        store.setAssistantWifiGrant(chat, home, false)
        store.setAssistantWifiAccessPoint(chat, second, null)
        assertThat(read().deviceWifiGrants).isEmpty()
        data.edit {
            it.remove(stringSetPreferencesKey("assistantWifiGrants"))
            it[points] = setOf("${home.accessPointKey}=Mesh", "$second=Mesh")
        }
        assertThat(read().deviceWifiGrants).isEmpty()
        store.setAssistantWifiAccessPoint(chat, second, null)
        assertThat(read().deviceWifiGrants).isEmpty()
        assertThat(read().goEChargerSerials).containsExactly(home.deviceKey)
        assertThat(read().approvedWifiAccessPoints).containsExactly(home.accessPointKey, "Mesh")
    }

    @Test
    fun `assistant preferences default to off and opaque and persist across consumers`() = runTest {
        val dataStore = FakePreferenceDataStoreFactory().create("assistant-test")
        val factory = object : PreferenceDataStoreFactory {
            override fun create(name: String) = dataStore
        }
        val store = DefaultAppPreferencesStore(buildMeta, factory)
        assertThat(store.getAssistantWakeWordEnabledFlow().first()).isFalse()
        assertThat(store.getAssistantOverlayTransparencyFlow().first()).isEqualTo(0)

        store.setAssistantWakeWordEnabled(true)
        store.setAssistantOverlayTransparency(45)
        val reopened = DefaultAppPreferencesStore(buildMeta, factory)
        assertThat(reopened.getAssistantWakeWordEnabledFlow().first()).isTrue()
        assertThat(reopened.getAssistantOverlayTransparencyFlow().first()).isEqualTo(45)

        reopened.setAssistantWakeWordEnabled(false)
        reopened.setAssistantOverlayTransparency(100)
        assertThat(store.getAssistantWakeWordEnabledFlow().first()).isFalse()
        assertThat(store.getAssistantOverlayTransparencyFlow().first()).isEqualTo(60)
    }

    @Test
    fun `assistant font size and speech timeout persist across consumers`() = runTest {
        val dataStore = FakePreferenceDataStoreFactory().create("assistant-voice-options-test")
        val factory = object : PreferenceDataStoreFactory {
            override fun create(name: String) = dataStore
        }
        val store = DefaultAppPreferencesStore(buildMeta, factory)
        assertThat(store.getAssistantVoiceOptionsFlow().first()).isEqualTo(AssistantVoiceOptions(fontPercent = 100, speechTimeoutSeconds = 0))

        store.setAssistantOverlayFontSize(120)
        store.setAssistantSpeechTimeout(6)
        val reopened = DefaultAppPreferencesStore(buildMeta, factory)
        assertThat(reopened.getAssistantVoiceOptionsFlow().first()).isEqualTo(AssistantVoiceOptions(fontPercent = 120, speechTimeoutSeconds = 6))

        reopened.setAssistantOverlayFontSize(150)
        reopened.setAssistantSpeechTimeout(-1)
        assertThat(store.getAssistantVoiceOptionsFlow().first()).isEqualTo(AssistantVoiceOptions(fontPercent = 140, speechTimeoutSeconds = 0))
    }

    @Test
    fun `assistant overlay defaults and visibility settings persist independently`() = runTest {
        val dataStore = FakePreferenceDataStoreFactory().create("assistant-overlay-test")
        val factory = object : PreferenceDataStoreFactory {
            override fun create(name: String) = dataStore
        }
        val store = DefaultAppPreferencesStore(buildMeta, factory)
        assertThat(store.getAssistantVoiceOptionsFlow().first().overlay).isEqualTo(AssistantOverlayOptions())
        store.updateAssistantOverlayOptions { it.copy(showIdleDot = true, openControlsOnStart = false) }
        store.updateAssistantOverlayOptions {
            it.copy(
                textOnStart = AssistantOverlayOptions.TextOnStart.AlongsideDot,
                orientation = AssistantOverlayOptions.Orientation.Vertical,
                tap = AssistantOverlayOptions.Action.Chat,
                hold = AssistantOverlayOptions.Action.None,
            )
        }
        val reopened = DefaultAppPreferencesStore(buildMeta, factory)
        assertThat(reopened.getAssistantVoiceOptionsFlow().first().overlay).isEqualTo(
            AssistantOverlayOptions(
                true, false, AssistantOverlayOptions.TextOnStart.AlongsideDot, AssistantOverlayOptions.Orientation.Vertical,
                tap = AssistantOverlayOptions.Action.Chat, hold = AssistantOverlayOptions.Action.None,
            ),
        )
    }

    @Test
    fun `locked wake word requires an explicit grant for the current voice chat`() = runTest {
        val store = DefaultAppPreferencesStore(buildMeta, FakePreferenceDataStoreFactory())
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!first:example.org"))
        val other = chat.copy(roomId = RoomId("!second:example.org"))
        store.setAssistantChatEnabled(chat, true)
        store.setAssistantWakeWordWhileLocked(chat, true)
        assertThat(store.getAssistantChatFlow().first()?.wakeWordWhileLocked).isFalse()
        store.setAssistantVoiceEnabled(chat, true)
        store.setAssistantWakeWordWhileLocked(other, true)
        assertThat(store.getAssistantChatFlow().first()?.wakeWordWhileLocked).isFalse()
        store.setAssistantWakeWordWhileLocked(chat, true)
        assertThat(store.getAssistantChatFlow().first()?.wakeWordWhileLocked).isTrue()
        store.setAssistantVoiceEnabled(chat, false)
        store.setAssistantVoiceEnabled(chat, true)
        assertThat(store.getAssistantChatFlow().first()?.wakeWordWhileLocked).isFalse()
        store.setAssistantWakeWordWhileLocked(chat, true)
        store.setAssistantChatEnabled(other, true)
        assertThat(store.getAssistantChatFlow().first()?.wakeWordWhileLocked).isFalse()
    }

    @Test
    fun `existing Node grants survive assistant confirmation and clearing`() = runTest {
        val data = FakePreferenceDataStoreFactory().create("test")
        val store = DefaultAppPreferencesStore(buildMeta, object : PreferenceDataStoreFactory {
            override fun create(name: String) = data
        })
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!first:example.org"))
        data.edit {
            it[stringPreferencesKey("assistantChatSession")] = chat.sessionId.value
            it[stringPreferencesKey("assistantChatRoom")] = chat.roomId.value
            it[androidx.datastore.preferences.core.booleanPreferencesKey("assistantVoiceEnabled")] = true
        }
        store.setAssistantGoECharger(chat, "000123", true)
        store.setAssistantNetworkNodeEnabled(chat, true)
        store.setAssistantToolboxEnabled(chat, false)
        val pending = checkNotNull(store.getAndroidAssistantChatFlow().first())
        assertThat(pending.voiceEnabled).isTrue()
        assertThat(pending.confirmedAssistantDeviceId).isNull()

        store.setAndroidAssistantChat(pending.copy(confirmedAssistantUserId = "@bot:example.org", confirmedAssistantDeviceId = "BOT"))
        assertThat(store.getAndroidAssistantChatFlow().first()?.voiceEnabled).isTrue()
        store.setAndroidAssistantChat(null)
        assertThat(store.getAndroidAssistantChatFlow().first()).isNull()
        val node = checkNotNull(store.getAssistantChatFlow().first())
        assertThat(node.goEChargerSerials).containsExactly("000123")
        assertThat(node.networkNodeEnabled).isTrue()
        assertThat(node.toolboxEnabled).isFalse()
    }

    @Test
    fun `confirming another device in the same room requires its own voice approvals`() = runTest {
        val data = FakePreferenceDataStoreFactory().create("test")
        val store = DefaultAppPreferencesStore(buildMeta, object : PreferenceDataStoreFactory {
            override fun create(name: String) = data
        })
        val selected = AssistantChat(
            SessionId("@sample:example.org"), RoomId("!sample:example.org"),
            confirmedAssistantUserId = "@bot:example.org", confirmedAssistantDeviceId = "BOT",
        )
        store.setAndroidAssistantChat(selected)
        store.setAndroidAssistantDirectVoice(selected, true)
        store.setAndroidAssistantWakeWhileLocked(selected, true)
        store.setAndroidAssistantChat(selected)
        assertThat(store.getAndroidAssistantChatFlow().first()?.voiceEnabled).isTrue()
        assertThat(store.getAndroidAssistantChatFlow().first()?.wakeWordWhileLocked).isTrue()

        val replacement = selected.copy(confirmedAssistantDeviceId = "NEWBOT")
        store.setAndroidAssistantChat(replacement)
        store.setAndroidAssistantDirectVoice(selected, true)
        store.setAndroidAssistantWakeWhileLocked(selected, true)
        assertThat(store.getAndroidAssistantChatFlow().first()).isEqualTo(replacement)

        store.setAndroidAssistantDirectVoice(replacement, true)
        store.setAndroidAssistantWakeWhileLocked(selected, true)
        assertThat(store.getAndroidAssistantChatFlow().first()).isEqualTo(replacement.copy(voiceEnabled = true))
        store.setAndroidAssistantWakeWhileLocked(replacement, true)
        assertThat(store.getAndroidAssistantChatFlow().first()).isEqualTo(replacement.copy(voiceEnabled = true, wakeWordWhileLocked = true))
    }

    @Test
    fun `go-e serial remains local to the selected assistant chat`()  = runTest {
        val data = FakePreferenceDataStoreFactory().create("test")
        val store = DefaultAppPreferencesStore(buildMeta, object : PreferenceDataStoreFactory {
            override fun create(name: String) = data
        })
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!first:example.org"))
        val other = chat.copy(roomId = RoomId("!second:example.org"))
        store.setAssistantChatEnabled(chat, true)
        data.edit { it[stringPreferencesKey("assistantGoECharger")] = "000123" }
        assertThat(store.getAssistantChatFlow().first()?.goEChargerSerials).containsExactly("000123")
        assertThat(store.getAssistantChatFlow().first()?.approvedWifiAccessPoints).isEmpty()
        assertThat(store.getAssistantChatFlow().first()?.networkNodeEnabled).isFalse()
        store.setAssistantGoECharger(other, "000124", true)
        assertThat(store.getAssistantChatFlow().first()?.goEChargerSerials).containsExactly("000123")
        store.setAssistantGoECharger(chat, "000124", true)
        store.setAssistantGoECharger(chat, "000124", true)
        assertThat(store.getAssistantChatFlow().first()?.goEChargerSerials).containsExactly("000123", "000124")
        store.setAssistantGoECharger(chat, "000123", false)
        assertThat(store.getAssistantChatFlow().first()?.goEChargerSerials).containsExactly("000124")
        store.setAssistantChatEnabled(other, true)
        assertThat(store.getAssistantChatFlow().first()?.goEChargerSerials).isEmpty()
    }

    @Test
    fun `network switch and approved access points remain independent and belong to the selected chat`() = runTest {
        val store = createStore()
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!first:example.org"))
        val other = chat.copy(roomId = RoomId("!second:example.org"))
        val first = "1".repeat(64)
        val second = "2".repeat(64)
        store.setAssistantChatEnabled(chat, true)
        store.setAssistantGoECharger(chat, "000123", true)
        store.setAssistantWifiAccessPoint(other, first, "Example")
        assertThat(store.getAssistantChatFlow().first()?.approvedWifiAccessPoints).isEmpty()
        store.setAssistantWifiAccessPoint(chat, first, "Example=Wi-Fi")
        store.setAssistantWifiAccessPoint(chat, second, "Example=Wi-Fi")
        assertThat(store.getAssistantChatFlow().first()?.networkNodeEnabled).isFalse()
        store.setAssistantNetworkNodeEnabled(chat, true)
        store.setAssistantWifiAccessPoint(chat, first, null)
        assertThat(store.getAssistantChatFlow().first()?.approvedWifiAccessPoints).containsExactly(second, "Example=Wi-Fi")
        assertThat(store.getAssistantChatFlow().first()?.networkNodeEnabled).isTrue()
        store.setAssistantNetworkNodeEnabled(chat, false)
        assertThat(store.getAssistantChatFlow().first()?.approvedWifiAccessPoints).containsKey(second)
        store.setAssistantChatEnabled(other, true)
        assertThat(store.getAssistantChatFlow().first()?.approvedWifiAccessPoints).isEmpty()
    }

    @Test
    fun `network master migrates prior grants and preserves saved choices while paused`() = runTest {
        val store = createStore()
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!first:example.org"))
        val other = chat.copy(roomId = RoomId("!second:example.org"))
        store.setAssistantChatEnabled(chat, true)
        suspend fun current() = requireNotNull(store.getAssistantChatFlow().first())
        assertThat(current().networkAccessAllowed).isFalse()
        store.setAssistantToolEnabled(chat, "network", true)
        assertThat(current().networkAccessAllowed).isTrue()
        val point = "1".repeat(64)
        store.setAssistantWifiAccessPoint(chat, point, "Home")
        store.setAssistantNetworkAccessEnabled(chat, false)
        store.setAssistantNetworkAccessEnabled(other, true)
        assertThat(current().networkAccessAllowed).isFalse()
        assertThat(current().toolCapabilities).contains("network")
        assertThat(current().approvedWifiAccessPoints).containsEntry(point, "Home")
        store.setAssistantNetworkAccessEnabled(chat, true)
        assertThat(current().networkAccessAllowed).isTrue()
        store.setAssistantChatEnabled(other, true)
        assertThat(current().networkAccessAllowed).isFalse()
    }

    @Test
    fun `band observations preserve existing approvals and cannot approve or restore an access point`() = runTest {
        val store = createStore()
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!first:example.org"))
        val other = chat.copy(roomId = RoomId("!second:example.org"))
        val first = "1".repeat(64)
        val second = "2".repeat(64)
        store.setAssistantChatEnabled(chat, true)
        store.setAssistantWifiAccessPoint(chat, first, "Example Wi-Fi")
        store.setAssistantWifiAccessPoint(chat, second, "Example Wi-Fi")
        assertThat(store.getAssistantWifiAccessPointBandsFlow(chat).first()).isEmpty()
        val approved = store.getAssistantChatFlow().first()
        store.rememberAssistantWifiAccessPointBand(chat, first, AssistantWifiBand.GHZ_2_4)
        store.rememberAssistantWifiAccessPointBand(other, second, AssistantWifiBand.GHZ_5)
        assertThat(store.getAssistantWifiAccessPointBandsFlow(chat).first()).containsExactly(first, AssistantWifiBand.GHZ_2_4)
        assertThat(store.getAssistantChatFlow().first()).isEqualTo(approved)
        store.setAssistantWifiAccessPoint(chat, first, null)
        store.rememberAssistantWifiAccessPointBand(chat, first, AssistantWifiBand.GHZ_5)
        assertThat(store.getAssistantWifiAccessPointBandsFlow(chat).first()).isEmpty()
        assertThat(store.getAssistantChatFlow().first()?.approvedWifiAccessPoints).containsExactly(second, "Example Wi-Fi")
        store.rememberAssistantWifiAccessPointBand(chat, second, AssistantWifiBand.GHZ_5)
        store.setAssistantChatEnabled(other, true)
        assertThat(store.getAssistantWifiAccessPointBandsFlow(other).first()).isEmpty()
    }

    @Test
    fun `live location minimum distance defaults to 10`() = runTest {
        val store = DefaultAppPreferencesStore(
            buildMeta = buildMeta,
            preferenceDataStoreFactory = FakePreferenceDataStoreFactory(),
        )

        assertThat(store.getLiveLocationMinimumDistanceInMetersUpdateFlow().first()).isEqualTo(10)
    }

    @Test
    fun `live location minimum distance persists updates`() = runTest {
        val store = DefaultAppPreferencesStore(
            buildMeta = buildMeta,
            preferenceDataStoreFactory = FakePreferenceDataStoreFactory(),
        )

        store.setLiveLocationMinimumDistanceInMetersUpdate(25)

        assertThat(store.getLiveLocationMinimumDistanceInMetersUpdateFlow().first()).isEqualTo(25)
    }

    @Test
    fun `message text size defaults to 16`() = runTest {
        val store = createStore()

        assertThat(store.getMessageTextSizeFlow().first()).isEqualTo(MessageTextSize.DEFAULT)
    }

    @Test
    fun `message text size persists updates`() = runTest {
        val store = createStore()

        store.setMessageTextSize(20)

        assertThat(store.getMessageTextSizeFlow().first()).isEqualTo(20)
    }

    @Test
    fun `message text size is coerced into the supported range`() = runTest {
        val store = createStore()

        store.setMessageTextSize(99)

        assertThat(store.getMessageTextSizeFlow().first()).isEqualTo(MessageTextSize.MAX)
    }

    @Test
    fun `homeserver history is empty by default`() = runTest {
        val store = createStore()
        assertThat(store.getHomeserverHistoryFlow().first()).isEmpty()
    }

    @Test
    fun `adding homeservers keeps the most recent first`() = runTest {
        val store = createStore()

        store.addHomeserverToHistory("https://matrix.org")
        store.addHomeserverToHistory("https://example.com")

        assertThat(store.getHomeserverHistoryFlow().first())
            .containsExactly("https://example.com", "https://matrix.org")
            .inOrder()
    }

    @Test
    fun `adding an existing homeserver moves it to the front without duplicating`() = runTest {
        val store = createStore()

        store.addHomeserverToHistory("https://matrix.org")
        store.addHomeserverToHistory("https://example.com")
        store.addHomeserverToHistory("https://matrix.org")

        assertThat(store.getHomeserverHistoryFlow().first())
            .containsExactly("https://matrix.org", "https://example.com")
            .inOrder()
    }

    @Test
    fun `homeservers are normalised and deduplicated case-insensitively`() = runTest {
        val store = createStore()

        store.addHomeserverToHistory("  HTTPS://Matrix.ORG  ")
        store.addHomeserverToHistory("https://matrix.org")

        assertThat(store.getHomeserverHistoryFlow().first())
            .containsExactly("https://matrix.org")
    }

    @Test
    fun `blank homeservers are ignored`() = runTest {
        val store = createStore()

        store.addHomeserverToHistory("   ")

        assertThat(store.getHomeserverHistoryFlow().first()).isEmpty()
    }

    @Test
    fun `homeserver history is capped to the most recent entries`() = runTest {
        val store = createStore()

        repeat(25) { index ->
            store.addHomeserverToHistory("https://server$index.org")
        }

        val history = store.getHomeserverHistoryFlow().first()
        assertThat(history).hasSize(20)
        assertThat(history.first()).isEqualTo("https://server24.org")
        assertThat(history.last()).isEqualTo("https://server5.org")
    }

    @Test
    fun `other accounts section is expanded by default`() = runTest {
        val store = createStore()

        assertThat(store.isOtherAccountsExpandedFlow().first()).isTrue()
    }

    @Test
    fun `other accounts expanded state persists updates`() = runTest {
        val store = createStore()

        store.setOtherAccountsExpanded(false)
        assertThat(store.isOtherAccountsExpandedFlow().first()).isFalse()

        store.setOtherAccountsExpanded(true)
        assertThat(store.isOtherAccountsExpandedFlow().first()).isTrue()
    }

    @Test
    fun `assistant selection replaces the previous chat and ignores a stale disable`() = runTest {
        val store = createStore()
        val firstChat = AssistantChat(SessionId("@first:example.org"), RoomId("!sample:example.org"))
        val secondChat = firstChat.copy(sessionId = SessionId("@second:example.org"))

        assertThat(store.getAssistantChatFlow().first()).isNull()
        store.setAssistantChatEnabled(firstChat, true)
        assertThat(store.getAssistantChatFlow().first()).isEqualTo(firstChat)

        store.setAssistantChatEnabled(secondChat, true)
        store.setAssistantChatEnabled(firstChat, false)
        assertThat(store.getAssistantChatFlow().first()).isEqualTo(secondChat)

        store.setAssistantChatEnabled(secondChat, false)
        assertThat(store.getAssistantChatFlow().first()).isNull()
    }

    @Test
    fun `assistant voice consent applies only to the selected chat`() = runTest {
        val store = createStore()
        val firstChat = AssistantChat(SessionId("@example:example.org"), RoomId("!first:example.org"))
        val secondChat = firstChat.copy(roomId = RoomId("!second:example.org"))
        store.setAssistantChatEnabled(firstChat, true)
        assertThat(store.getAssistantChatFlow().first()?.voiceEnabled).isFalse()
        store.setAssistantVoiceEnabled(firstChat, true)
        store.setAssistantChatEnabled(firstChat, true)
        assertThat(store.getAssistantChatFlow().first()).isEqualTo(firstChat.copy(voiceEnabled = true))

        store.setAssistantChatEnabled(secondChat, true)
        store.setAssistantVoiceEnabled(firstChat, true)
        assertThat(store.getAssistantChatFlow().first()).isEqualTo(secondChat)
    }

    @Test
    fun `reset removes the assistant selection`() = runTest {
        val store = createStore()
        val chat = AssistantChat(SessionId("@example:example.org"), RoomId("!sample:example.org"))
        store.setAssistantChatEnabled(chat, true)

        store.reset()

        assertThat(store.getAssistantChatFlow().first()).isNull()
    }

    private fun createStore() = DefaultAppPreferencesStore(
        buildMeta = buildMeta,
        preferenceDataStoreFactory = FakePreferenceDataStoreFactory(),
    )

    @Test
    fun `tool grants are opt in scoped to the target and independently revocable`() = runTest {
        val store = createStore()
        val first = AssistantChat(SessionId("@example:example.org"), RoomId("!first:example.org"))
        val second = first.copy(roomId = RoomId("!second:example.org"))
        store.setAssistantChatEnabled(first, true)
        assertThat(store.getAssistantChatFlow().first()?.toolCapabilities).isEmpty()
        store.setAssistantToolEnabled(first, "maps", true)
        store.setAssistantToolEnabled(first, "future", true)
        store.setAssistantChatEnabled(first, true)
        assertThat(store.getAssistantChatFlow().first()?.toolCapabilities).containsExactly("maps", "future")
        store.setAssistantToolEnabled(first, "maps", false)
        assertThat(store.getAssistantChatFlow().first()?.toolCapabilities).containsExactly("future")
        store.setAssistantChatEnabled(second, true)
        store.setAssistantToolEnabled(first, "maps", true)
        assertThat(store.getAssistantChatFlow().first()?.toolCapabilities).isEmpty()
        store.setAssistantToolEnabled(second, "maps", true)
        store.setAssistantChatEnabled(second, false)
        store.setAssistantChatEnabled(second, true)
        assertThat(store.getAssistantChatFlow().first()?.toolCapabilities).isEmpty()
    }

    @Test
    fun `Maps history is an opt in local setting scoped to the current Toolbox target`() = runTest {
        val store = createStore()
        val first = AssistantChat(SessionId("@example:example.org"), RoomId("!first:example.org"))
        val second = first.copy(roomId = RoomId("!second:example.org"))
        store.setAssistantChatEnabled(first, true)
        store.setAssistantToolboxEnabled(first, false)
        store.setAssistantMapsNavigationHistoryEnabled(first, true)
        assertThat(store.getAssistantChatFlow().first()?.mapsNavigationHistoryEnabled).isFalse()
        store.setAssistantToolboxEnabled(first, true)
        store.setAssistantMapsNavigationHistoryEnabled(first, true)
        assertThat(store.getAssistantChatFlow().first()?.mapsNavigationHistoryEnabled).isTrue()
        assertThat(store.getAssistantChatFlow().first()?.toolCapabilities).isEmpty()
        store.setAssistantMapsNavigationHistoryEnabled(first, false)
        assertThat(store.getAssistantChatFlow().first()?.mapsNavigationHistoryEnabled).isFalse()
        store.setAssistantMapsNavigationHistoryEnabled(first, true)
        store.setAndroidAssistantChat(null)
        assertThat(store.getAssistantChatFlow().first()?.mapsNavigationHistoryEnabled).isTrue()
        store.setAssistantChatEnabled(second, true)
        store.setAssistantMapsNavigationHistoryEnabled(first, true)
        assertThat(store.getAssistantChatFlow().first()?.mapsNavigationHistoryEnabled).isFalse()
    }

    @Test
    fun `each approved app retains its own settings while disabled and scopes clear on target change`() = runTest {
        val store = createStore()
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!first:example.org"))
        val other = chat.copy(roomId = RoomId("!second:example.org"))
        val app = AssistantToolApp("clock-one", "example.one.clock")
        val second = AssistantToolApp("clock-two", "example.two.clock")
        store.setAssistantChatEnabled(chat, true)
        store.setAssistantToolApp(chat, "clock", app, true)
        store.setAssistantToolApp(chat, "clock", second, true)
        store.setAssistantToolAppAction(chat, "clock", app.alias, "clock.alarm.set", true)
        store.setAssistantToolAppAction(chat, "clock", second.alias, "clock.timer.set", true)
        store.setAssistantToolDefaultApp(chat, "clock", app.alias)
        store.setAssistantToolApp(chat, "clock", app, false)
        val saved = checkNotNull(store.getAssistantChatFlow().first())
        assertThat(saved.toolApps.getValue("clock")).containsExactly(
            app.copy(commands = setOf("clock.alarm.set"), enabled = false), second.copy(commands = setOf("clock.timer.set")),
        )
        assertThat(saved.toolDefaultAppAliases).containsEntry("clock", app.alias)
        store.setAssistantToolCalendar(chat, 3L, true)
        assertThat(store.getAssistantChatFlow().first()?.toolCalendarIds).containsExactly(3L)
        store.setAssistantChatEnabled(other, true)
        val switched = checkNotNull(store.getAssistantChatFlow().first())
        assertThat(switched.toolApps).isEmpty()
        assertThat(switched.toolDefaultAppAliases).isEmpty()
        assertThat(switched.toolCalendarIds).isEmpty()
    }
}

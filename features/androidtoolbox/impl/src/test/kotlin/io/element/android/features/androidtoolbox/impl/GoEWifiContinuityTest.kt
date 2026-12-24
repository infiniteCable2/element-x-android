/* SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial. */

package io.element.android.features.androidtoolbox.impl

import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.test.RecordingAndroidToolLauncher
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantWifiBand
import io.element.android.libraries.preferences.api.store.AssistantWifiGrant
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [34])
class GoEWifiContinuityTest : RobolectricTest() {
    private val handle = mockk<Network>()
    private val listeners = mutableListOf<ConnectivityManager.NetworkCallback>()
    private lateinit var capabilities: NetworkCapabilities
    private val manager = mockk<ConnectivityManager> {
        every { registerDefaultNetworkCallback(capture(listeners)) } just Runs
        every { unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) } just Runs
        every { activeNetwork } returns handle
        every { getNetworkCapabilities(handle) } answers { capabilities }
    }
    private val location = mockk<LocationManager> { every { isLocationEnabled } returns true }
    private val context = mockk<Context> {
        every { getSystemService(ConnectivityManager::class.java) } returns manager
        every { getSystemService(LocationManager::class.java) } returns location
        every { checkSelfPermission(any()) } returns PackageManager.PERMISSION_GRANTED
    }
    private val wifi = ApprovedWifiAccess(context)
    private val reader = GoEChargerNetwork(context, wifi)
    private val home = "02:00:00:00:00:01"
    private val away = "02:00:00:00:00:02"

    private fun connect(address: String, mhz: Int = 2412, profile: Int = 1) {
        val info = mockk<WifiInfo> {
            every { ssid } returns "Same"
            every { bssid } returns address
            every { networkId } returns profile
            every { currentSecurityType } returns WifiInfo.SECURITY_TYPE_PSK
            every { frequency } returns mhz
            every { apMldMacAddress } returns null
        }
        capabilities = mockk {
            every { hasTransport(any()) } answers { firstArg<Int>() == NetworkCapabilities.TRANSPORT_WIFI }
            every { hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) } returns true
            every { transportInfo } returns info
        }
        listeners.last().onCapabilitiesChanged(handle, capabilities)
    }

    private suspend fun read(duringRead: () -> Unit = {}): AndroidToolResult {
        val grants = listOf(home, away).map { checkNotNull(wifiAccessPointKey(1, it, WifiInfo.SECURITY_TYPE_PSK, "Same")) }
        val chat = AssistantChat(
            SessionId("@owner:example.org"),
            RoomId("!room:example.org"),
            toolCapabilities = setOf(AndroidToolCapabilities.NETWORK),
            networkNodeEnabled = true,
            goEChargerSerials = setOf("000123"),
            approvedWifiAccessPoints = grants.associateWith { "Same" },
            deviceWifiGrants = grants.map { AssistantWifiGrant.charger("000123", it) }.toSet(),
        )
        val selection = MutableStateFlow<AssistantChat?>(chat)
        val prefs = mockk<AppPreferencesStore> { every { getAssistantChatFlow() } returns selection }
        val network = mockk<GoEChargerNetwork> {
            every { wifi } returns this@GoEWifiContinuityTest.wifi
            every { isCurrent(any()) } answers { reader.isCurrent(firstArg()) }
            every { availabilityFailure() } returns null
            coEvery { read(any(), any(), any()) } coAnswers {
                duringRead()
                AndroidToolResult.Success(JsonObject(emptyMap()))
            }
        }
        return GoEChargerToolModule(network, prefs).execute(
            AndroidToolCapabilities.NETWORK_DEVICE_READ_V2,
            buildJsonObject {
                put("plugin", "go-e")
                put("deviceKey", "000123")
            },
            RecordingAndroidToolLauncher(),
        ) { chat.toolCapabilities }
    }

    @Test
    fun `returning to the same approved access point cannot release a pending reply`() = runTest {
        wifi.observe().use {
            connect(home)
            val allowed = checkNotNull((read() as AndroidToolResult.Success).canDisclose)
            assertThat(allowed()).isTrue()
            connect(away)
            assertThat(allowed()).isFalse()
            connect(home)
            assertThat(allowed()).isFalse()
            assertThat((read() as AndroidToolResult.Success).canDisclose!!.invoke()).isTrue()
        }
    }

    @Test
    fun `in flight across a fast round trip fails even when the flow skips the intermediate value`() = runTest {
        wifi.observe().use {
            connect(home)
            val response = read {
                connect(away)
                connect(home)
            }
            assertThat((response as? AndroidToolResult.Failure)?.reason).isEqualTo(AndroidToolResult.Reason.GO_E_WIFI_CHANGED)
        }
    }

    @Test
    fun `a lost association cannot resume an old operation on the same handle`() {
        wifi.observe().use {
            connect(home)
            val first = GoEChargerNetwork.Binding("000123", checkNotNull(wifi.current()))
            listeners.last().onLost(handle)
            listeners.last().onAvailable(handle)
            connect(home)
            assertThat(reader.isCurrent(first)).isFalse()
        }
    }

    @Test
    fun `refresh rejects the retired listener and pending operations`() {
        wifi.observe().use {
            connect(home)
            val first = GoEChargerNetwork.Binding("000123", checkNotNull(wifi.current()))
            val retired = listeners.last()
            wifi.refresh()
            retired.onCapabilitiesChanged(handle, capabilities)
            assertThat(wifi.current()).isNull()
            connect(home)
            assertThat(reader.isCurrent(first)).isFalse()
        }
    }

    @Test
    fun `a connection lost while Android reports capabilities cannot be returned as current`() {
        wifi.observe().use {
            connect(home)
            every { manager.getNetworkCapabilities(handle) } answers {
                listeners.last().onLost(handle)
                capabilities
            }
            assertThat(wifi.current()).isNull()
        }
    }

    @Test
    fun `frequency and profile number updates preserve the connection and unrelated losses are ignored`() {
        wifi.observe().use {
            connect(home)
            val first = GoEChargerNetwork.Binding("000123", checkNotNull(wifi.current()))
            connect(home, mhz = 5200, profile = 7)
            listeners.last().onLost(mockk())
            assertThat(reader.isCurrent(first)).isTrue()
            assertThat(wifi.activeBand.value).isEqualTo(ApprovedWifiAccess.BandObservation(first.connection, AssistantWifiBand.GHZ_5))
        }
    }
}

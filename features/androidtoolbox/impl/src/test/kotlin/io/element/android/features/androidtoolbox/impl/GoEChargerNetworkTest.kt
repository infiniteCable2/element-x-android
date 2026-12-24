/* SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial. */

package io.element.android.features.androidtoolbox.impl

import android.net.Network
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiInfo
import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AndroidToolResult.Reason
import io.element.android.features.androidtoolbox.test.RecordingAndroidToolLauncher
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantWifiGrant
import io.element.android.libraries.preferences.api.store.AssistantWifiBand
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException

class GoEChargerNetworkTest {
    @Test
    fun `two trusted networks and chargers do not grant the cross product`() = runTest {
        val home = "a".repeat(64)
        val away = "b".repeat(64)
        val chat = AssistantChat(
            SessionId("@owner:example.org"),
            RoomId("!room:example.org"),
            toolCapabilities = setOf(AndroidToolCapabilities.NETWORK, AndroidToolCapabilities.NETWORK_DEVICE_STOP),
            networkNodeEnabled = true,
            goEChargerSerials = setOf("000123", "000124"),
            approvedWifiAccessPoints = mapOf(home to "Same name", away to "Same name"),
        )
        fun point(key: String) = ApprovedWifiAccess.Connection(mockk<Network>(), ApprovedWifiAccess.AccessPoint(key, "Same name"))
        val links = MutableStateFlow<ApprovedWifiAccess.Connection?>(point(home))
        val selected = MutableStateFlow<AssistantChat?>(chat)
        val access = mockk<ApprovedWifiAccess> {
            every { connection } returns links
            every { current() } answers { links.value }
        }
        val requests = mutableListOf<String>()
        val network = mockk<GoEChargerNetwork> {
            every { wifi } returns access
            every { isCurrent(any()) } answers { firstArg<GoEChargerNetwork.Binding>().connection == links.value }
            coEvery { read(any(), any(), any()) } coAnswers {
                requests += firstArg<GoEChargerNetwork.Binding>().serial
                AndroidToolResult.Success(JsonObject(emptyMap()))
            }
        }
        val prefs = mockk<AppPreferencesStore> { every { getAssistantChatFlow() } returns selected }
        val module = GoEChargerToolModule(network, prefs)
        suspend fun read(serial: String) = module.execute(
            AndroidToolCapabilities.NETWORK_DEVICE_READ_V2,
            buildJsonObject {
                put("plugin", "go-e")
                put("deviceKey", serial)
            },
            RecordingAndroidToolLauncher(),
        ) { chat.toolCapabilities }

        val cross = read("000124")
        assertThat(requests).isEmpty()
        assertThat((cross as AndroidToolResult.Failure).reason).isEqualTo(Reason.GO_E_WIFI_NOT_APPROVED)
        val here = AssistantWifiGrant.charger("000123", home)
        val there = AssistantWifiGrant.charger("000124", away)
        selected.value = chat.copy(deviceWifiGrants = setOf(here, there))
        assertThat((read("000124") as AndroidToolResult.Failure).reason).isEqualTo(Reason.GO_E_WIFI_NOT_APPROVED)
        for (command in listOf(AndroidToolCapabilities.NETWORK_DEVICE_HISTORY, AndroidToolCapabilities.NETWORK_DEVICE_STOP)) {
            val result = module.execute(
                command,
                buildJsonObject {
                    put("plugin", "go-e")
                    put("deviceKey", "000124")
                    if (command == AndroidToolCapabilities.NETWORK_DEVICE_HISTORY) put("limit", 3)
                },
                RecordingAndroidToolLauncher(),
            ) { chat.toolCapabilities }
            assertThat((result as AndroidToolResult.Failure).reason).isEqualTo(Reason.GO_E_WIFI_NOT_APPROVED)
        }
        selected.value = chat.copy(goEChargerSerials = setOf("000124"), deviceWifiGrants = setOf(there))
        val legacy = module.execute(
            AndroidToolCapabilities.NETWORK_DEVICE_READ,
            JsonObject(emptyMap()),
            RecordingAndroidToolLauncher(),
        ) { chat.toolCapabilities }
        assertThat((legacy as AndroidToolResult.Failure).reason).isEqualTo(Reason.GO_E_WIFI_NOT_APPROVED)
        selected.value = chat.copy(deviceWifiGrants = setOf(here, there))
        val first = read("000123") as AndroidToolResult.Success
        assertThat(first.canDisclose!!.invoke()).isTrue()
        selected.value = chat.copy(deviceWifiGrants = setOf(there))
        assertThat(first.canDisclose!!.invoke()).isFalse()
        selected.value = chat.copy(deviceWifiGrants = setOf(here, there))
        links.value = point(away)
        assertThat((read("000123") as AndroidToolResult.Failure).reason).isEqualTo(Reason.GO_E_WIFI_NOT_APPROVED)
        assertThat(read("000124") is AndroidToolResult.Success).isTrue()
        assertThat(requests).containsExactly("000123", "000124").inOrder()
    }

    @Test
    fun `history uses the status grant and checks the same assigned device and WLAN`() = runTest {
        val chat = AssistantChat(
            SessionId("@sample:example.org"),
            RoomId("!sample:example.org"),
            voiceEnabled = false,
            toolboxEnabled = false,
            toolCapabilities = setOf(AndroidToolCapabilities.NETWORK),
            goEChargerSerials = setOf("000123"),
            networkNodeEnabled = true,
            approvedWifiAccessPoints = mapOf("sample-approved-wifi" to "Sample WLAN"),
            deviceWifiGrants = setOf(AssistantWifiGrant.charger("000123", "sample-approved-wifi")),
        )
        val selected = MutableStateFlow<AssistantChat?>(chat)
        val connected = ApprovedWifiAccess.Connection(mockk<Network>(), ApprovedWifiAccess.AccessPoint("sample-other-wifi", "Other WLAN"))
        val wifi = mockk<ApprovedWifiAccess> { every { current() } returns connected }
        val network = mockk<GoEChargerNetwork> { every { this@mockk.wifi } returns wifi }
        val preferences = mockk<AppPreferencesStore> { every { getAssistantChatFlow() } returns selected }
        val module = GoEChargerToolModule(network, preferences)
        val launcher = RecordingAndroidToolLauncher()

        suspend fun history(deviceKey: String) = module.execute(
            AndroidToolCapabilities.NETWORK_DEVICE_HISTORY,
            buildJsonObject {
                put("plugin", "go-e")
                put("deviceKey", deviceKey)
                put("limit", 3)
            },
            launcher,
        ) { chat.toolCapabilities } as AndroidToolResult.Failure

        assertThat(history("000123").reason).isEqualTo(Reason.GO_E_WIFI_NOT_APPROVED)
        assertThat(history("000124").reason).isEqualTo(Reason.GO_E_DEVICE_NOT_APPROVED)

        selected.value = chat.copy(toolCapabilities = chat.toolCapabilities + "${AndroidToolCapabilities.NETWORK_DEVICE_READ_V2}.disabled")
        assertThat(history("000123").reason).isEqualTo(Reason.NOT_AUTHORIZED)
    }

    @Test
    fun `bands describe observed frequencies without becoming part of the approved link`() {
        val link = ApprovedWifiAccess.Connection(mockk<Network>(), ApprovedWifiAccess.AccessPoint("sample-key", "Example WLAN"))
        val band24 = ApprovedWifiAccess.BandObservation(link, checkNotNull(wifiBand(2412)))
        val band5 = ApprovedWifiAccess.BandObservation(link.copy(), checkNotNull(wifiBand(5180)))
        assertThat(band24.band).isEqualTo(AssistantWifiBand.GHZ_2_4)
        assertThat(band5.band).isEqualTo(AssistantWifiBand.GHZ_5)
        assertThat(band5.connection).isEqualTo(band24.connection)
        assertThat(wifiBand(5935)).isEqualTo(AssistantWifiBand.GHZ_6)
        assertThat(wifiBand(58320)).isEqualTo(AssistantWifiBand.GHZ_60)
        assertThat(wifiBand(-1)).isNull()
    }

    @Test
    fun `wifi key survives Android profile renumbering but requires the same access point and security mode`() {
        val ssid = "Example WLAN"
        val bssid = "02:11:22:33:44:55"
        val key = wifiAccessPointKey(3, bssid, WifiInfo.SECURITY_TYPE_PSK, ssid)
        assertThat(key).hasLength(64)
        assertThat(wifiAccessPointKey(4, bssid, WifiInfo.SECURITY_TYPE_PSK, ssid)).isEqualTo(key)
        assertThat(wifiAccessPointKey(3, "02:11:22:33:44:56", WifiInfo.SECURITY_TYPE_PSK, ssid)).isNotEqualTo(key)
        assertThat(wifiAccessPointKey(3, bssid, WifiInfo.SECURITY_TYPE_SAE, ssid)).isNotEqualTo(key)
        assertThat(wifiAccessPointKey(3, bssid, WifiInfo.SECURITY_TYPE_PSK, "Another WLAN")).isNotEqualTo(key)
        assertThat(wifiAccessPointKey(-1, bssid, WifiInfo.SECURITY_TYPE_PSK, ssid)).isNull()
        assertThat(wifiAccessPointKey(3, "02:00:00:00:00:00", WifiInfo.SECURITY_TYPE_PSK, ssid)).isNull()
        assertThat(wifiAccessPointKey(3, bssid, WifiInfo.SECURITY_TYPE_OPEN, ssid)).isNull()
        assertThat(wifiAccessPointKey(3, bssid, WifiInfo.SECURITY_TYPE_OWE, ssid)).isNull()
    }

    @Test
    fun `a read requires both switches and an approved access point and stops when the WLAN or local grant changes`() = runTest {
        val key = "1".repeat(64)
        val chat = AssistantChat(
            SessionId("@sample:example.org"),
            RoomId("!sample:example.org"),
            voiceEnabled = true,
            toolCapabilities = setOf(AndroidToolCapabilities.NETWORK),
            goEChargerSerials = setOf("000123"),
            networkNodeEnabled = true,
            approvedWifiAccessPoints = mapOf(key to "Sample WLAN"),
            deviceWifiGrants = setOf(AssistantWifiGrant.charger("000123", key)),
        )
        val approved = ApprovedWifiAccess.Connection(mockk<Network>(), ApprovedWifiAccess.AccessPoint(key, "Sample WLAN"))
        val unknown = approved.copy(accessPoint = ApprovedWifiAccess.AccessPoint("2".repeat(64), "Sample WLAN"))
        val selections = MutableStateFlow<AssistantChat?>(chat)
        val connections = MutableStateFlow<ApprovedWifiAccess.Connection?>(approved)
        val wifi = mockk<ApprovedWifiAccess> {
            every { connection } returns connections
            every { current() } answers { connections.value }
        }
        var started = CompletableDeferred<Unit>()
        var respond = false
        val requestedSerials = mutableListOf<String>()
        val network = mockk<GoEChargerNetwork> {
            every { this@mockk.wifi } returns wifi
            every { availabilityFailure() } returns null
            every { isCurrent(any()) } answers { firstArg<GoEChargerNetwork.Binding>().connection == connections.value }
            coEvery { read(any(), any(), any()) } coAnswers {
                requestedSerials += firstArg<GoEChargerNetwork.Binding>().serial
                started.complete(Unit)
                if (respond) AndroidToolResult.Success(JsonObject(emptyMap())) else awaitCancellation()
            }
        }
        val prefs = mockk<AppPreferencesStore> { every { getAssistantChatFlow() } returns selections }
        val module = GoEChargerToolModule(network, prefs)
        suspend fun invoke() = module.execute(
            AndroidToolCapabilities.NETWORK_DEVICE_READ,
            JsonObject(emptyMap()),
            RecordingAndroidToolLauncher(),
        ) { setOf(AndroidToolCapabilities.NETWORK) } as AndroidToolResult.Failure

        selections.value = chat.copy(networkNodeEnabled = false)
        assertThat(invoke().reason).isEqualTo(Reason.NOT_AUTHORIZED)
        selections.value = chat.copy(toolCapabilities = emptySet())
        assertThat(invoke().reason).isEqualTo(Reason.NOT_AUTHORIZED)
        selections.value = chat
        connections.value = unknown
        assertThat(invoke().reason).isEqualTo(Reason.GO_E_WIFI_NOT_APPROVED)
        assertThat(started.isCompleted).isFalse()

        connections.value = approved
        val roaming = async { invoke() }
        started.await()
        connections.value = unknown
        assertThat(roaming.await().reason).isEqualTo(Reason.GO_E_WIFI_CHANGED)

        connections.value = approved
        started = CompletableDeferred()
        val revoked = async { invoke() }
        started.await()
        selections.value = chat.copy(approvedWifiAccessPoints = emptyMap())
        assertThat(revoked.await().reason).isEqualTo(Reason.NOT_AUTHORIZED)

        selections.value = chat.copy(
            goEChargerSerials = setOf("000123", "000124"),
            deviceWifiGrants = chat.deviceWifiGrants + AssistantWifiGrant.charger("000124", key),
        )
        assertThat(invoke().reason).isEqualTo(Reason.GO_E_TARGET_REQUIRED)
        assertThat(requestedSerials).containsExactly("000123", "000123")
        suspend fun invokeV2(key: String) = module.execute(
            AndroidToolCapabilities.NETWORK_DEVICE_READ_V2,
            JsonObject(mapOf("plugin" to JsonPrimitive("go-e"), "deviceKey" to JsonPrimitive(key))),
            RecordingAndroidToolLauncher(),
        ) { setOf(AndroidToolCapabilities.NETWORK) }
        assertThat((invokeV2("000125") as AndroidToolResult.Failure).reason).isEqualTo(Reason.GO_E_DEVICE_NOT_APPROVED)
        assertThat((invokeV2("192.0.2.10") as AndroidToolResult.Failure).reason).isEqualTo(Reason.INVALID_PARAMS)
        started = CompletableDeferred()
        val removedPair = async { invokeV2("000124") }
        started.await()
        selections.value = chat.copy(goEChargerSerials = setOf("000123", "000124"))
        assertThat((removedPair.await() as AndroidToolResult.Failure).reason).isEqualTo(Reason.NOT_AUTHORIZED)
        selections.value = chat.copy(
            goEChargerSerials = setOf("000123", "000124"),
            deviceWifiGrants = chat.deviceWifiGrants + AssistantWifiGrant.charger("000124", key),
        )
        started = CompletableDeferred()
        val removedDevice = async { invokeV2("000124") }
        started.await()
        selections.value = chat
        assertThat((removedDevice.await() as AndroidToolResult.Failure).reason).isEqualTo(Reason.NOT_AUTHORIZED)
        selections.value = chat.copy(
            goEChargerSerials = setOf("000123", "000124"),
            deviceWifiGrants = chat.deviceWifiGrants + AssistantWifiGrant.charger("000124", key),
        )
        respond = true
        assertThat((invokeV2("000124") as AndroidToolResult.Success).payload["deviceKey"]).isEqualTo(JsonPrimitive("000124"))
        assertThat((invokeV2("000123") as AndroidToolResult.Success).payload["deviceKey"]).isEqualTo(JsonPrimitive("000123"))
        assertThat(requestedSerials).containsExactly("000123", "000123", "000124", "000124", "000124", "000123").inOrder()
    }

    @Test
    fun `remembered addresses are isolated by WLAN access point and serial and can be discarded independently`() {
        val first = GoEAddressCache.Key("sample-first-ap", "000123")
        val second = first.copy(serial = "000124")
        val roaming = first.copy(approvedAccessPoint = "sample-second-ap")
        val oldAddress = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        val newAddress = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))
        val cache = GoEAddressCache()
        cache.remember(first, oldAddress)
        cache.remember(second, newAddress)
        assertThat(cache.get(first)).isEqualTo(oldAddress)
        assertThat(cache.get(roaming)).isNull()
        cache.remove(first)
        assertThat(cache.get(first)).isNull()
        assertThat(cache.get(second)).isEqualTo(newAddress)
        cache.remember(first, newAddress)
        assertThat(cache.get(first)).isEqualTo(newAddress)
    }

    @Test
    fun `the configured go-e key contains exactly six digits`() {
        assertThat(validGoESerial(" 000123 ")).isEqualTo("000123")
        assertThat(validGoESerial("192.168.0.10")).isNull()
    }

    @Test
    fun `device status confirms the serial and exposes only typed readings`() {
        val data = buildJsonObject {
            put("sse", "000123")
            put("car", 2)
            put("alw", true)
            put("acu", 16)
            put("irrelevant", "External device text")
        }
        assertThat(goEStatus(data, "000124", "192.0.2.10")).isNull()
        val numericSerial = JsonObject(data + ("sse" to JsonPrimitive(123456)))
        assertThat(goEStatus(numericSerial, "123456", "192.0.2.10")).isNull()
        val status = checkNotNull(goEStatus(data, "000123", "192.0.2.10"))
        assertThat(status.keys).containsExactly("device", "address", "chargingState", "chargingAllowed", "allowedCurrentAmps")
        assertThat(status["chargingState"]).isEqualTo(JsonPrimitive("charging"))
        assertThat(status["allowedCurrentAmps"]).isEqualTo(JsonPrimitive(16))
    }

    @Test
    fun `discovery separates no match from Android failure rejected target and permission denial`() {
        val evidence = GoEDiscoveryEvidence()
        val wlan = mockk<Network>()
        assertThat(evidence.failure()).isEqualTo(goEFailure(Reason.GO_E_DISCOVERY_TIMEOUT))
        evidence.discoveryFailed(permissionDenied = false)
        assertThat(evidence.failure()).isEqualTo(goEFailure(Reason.GO_E_DISCOVERY_FAILED))
        assertThat(evidence.chargerAddress(chargerAnnouncement(wlan, httpPort = 81), wlan, "000123") { true }).isNull()
        assertThat(evidence.failure().reason).isEqualTo(Reason.GO_E_SERVICE_MISMATCH)
        assertThat(evidence.failure().message).contains("HTTP port")
        evidence.discoveryFailed(permissionDenied = true)
        assertThat(evidence.failure().reason).isEqualTo(Reason.PERMISSION_REQUIRED)
    }

    @Test
    fun `discovery rejects invalid or repeated TXT serial even for the named target`() {
        val wlan = mockk<Network>()
        val serialData = listOf(
            mapOf("serial" to null),
            mapOf("serial" to ""),
            mapOf("serial" to " 000123 "),
            mapOf("serial" to "bad-private-value"),
            mapOf("serial" to "000124"),
            mapOf("serial" to "000123", "Serial" to "000123"),
            mapOf("serial" to "000123", "Serial" to "000124"),
        )
        for (attributes in serialData) {
            val evidence = GoEDiscoveryEvidence()
            val service = chargerAnnouncement(wlan, serial = null, extraAttributes = attributes)
            assertThat(evidence.chargerAddress(service, wlan, "000123") { error("Must reject before routing") }).isNull()
            assertThat(evidence.failure().reason).isEqualTo(Reason.GO_E_DISCOVERY_SERIAL_MISMATCH)
            assertThat(evidence.failure().message).doesNotContain("bad-private-value")
            assertThat(evidence.failure().message).doesNotContain("000124")
        }
        val inconsistentTarget = GoEDiscoveryEvidence()
        val contradictoryName = chargerAnnouncement(wlan, name = "go-eCharger_000124")
        assertThat(inconsistentTarget.chargerAddress(contradictoryName, wlan, "000123") { error("Must reject before routing") }).isNull()
        assertThat(inconsistentTarget.failure().reason).isEqualTo(Reason.GO_E_DISCOVERY_SERIAL_MISMATCH)

        val otherCharger = GoEDiscoveryEvidence()
        val other = chargerAnnouncement(wlan, "000124", name = "go-eCharger_000124")
        assertThat(otherCharger.canResolve(other, wlan, "000123", atCapacity = false)).isTrue()
        assertThat(otherCharger.chargerAddress(other, wlan, "000123") { true }).isNull()
        assertThat(otherCharger.failure()).isEqualTo(goEFailure(Reason.GO_E_DISCOVERY_TIMEOUT))

        val unrelated = GoEDiscoveryEvidence()
        val webService = mockk<NsdServiceInfo> {
            every { network } returns wlan
            every { serviceName } returns "Sample device"
            every { attributes } returns emptyMap()
            every { port } returns 0
        }
        assertThat(unrelated.chargerAddress(webService, wlan, "000123") { true }).isNull()
        assertThat(unrelated.failure()).isEqualTo(goEFailure(Reason.GO_E_DISCOVERY_TIMEOUT))
    }

    @Test
    fun `shared discovery reads immutable TXT fields before checking the Android network`() {
        val wlan = mockk<Network>()
        val address = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        val manufacturer = "go-e".encodeToByteArray()
        val serial = "000123".encodeToByteArray()
        val attributes = mapOf("manufacturer" to manufacturer, "serial" to serial, "devicetype" to "go-eCharger_V4".encodeToByteArray())
        val info = chargerAnnouncement(wlan, addresses = listOf(address))
        every { info.attributes } returns attributes
        every { info.network } answers {
            manufacturer.fill(0)
            serial.fill(0)
            wlan
        }

        val evidence = GoEDiscoveryEvidence()
        assertThat(evidence.chargerAddress(info, wlan, "000123") { it == address }).isEqualTo(address)
    }

    @Test
    fun `only the exact named target can omit TXT serial on the approved network and port`() {
        val wlan = mockk<Network>()
        val address = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        val named = chargerAnnouncement(wlan, serial = null, addresses = listOf(address), withIdentity = false)
        val exact = GoEDiscoveryEvidence()
        assertThat(exact.chargerAddress(named, wlan, "000123") { it == address }).isNull()
        assertThat(exact.resolvedAddress()).isEqualTo(address)
        assertThat(exact.failure().reason).isEqualTo(Reason.GO_E_DISCOVERY_SERIAL_MISSING)
        val unreachable = GoEDiscoveryEvidence()
        assertThat(unreachable.chargerAddress(named, wlan, "000123") { false }).isNull()
        assertThat(unreachable.resolvedAddress()).isNull()
        val wrongNetwork = GoEDiscoveryEvidence()
        assertThat(wrongNetwork.chargerAddress(named, mockk(), "000123") { error("Must reject before routing") }).isNull()
        assertThat(wrongNetwork.resolvedAddress()).isNull()

        for (name in listOf("go-eCharger_000124", "go-eCharger_000123-copy", "unknown")) {
            val other = chargerAnnouncement(wlan, serial = null, addresses = listOf(address), name = name)
            val evidence = GoEDiscoveryEvidence()
            assertThat(evidence.chargerAddress(other, wlan, "000123") { error("Must reject before routing") }).isNull()
            assertThat(evidence.resolvedAddress()).isNull()
        }
        val otherPort = chargerAnnouncement(wlan, serial = null, httpPort = 81, addresses = listOf(address))
        val wrongPort = GoEDiscoveryEvidence()
        assertThat(wrongPort.chargerAddress(otherPort, wlan, "000123") { error("Must reject before routing") }).isNull()
        assertThat(wrongPort.resolvedAddress()).isNull()
    }

    @Test
    fun `ambiguous addresses never start HTTP or populate the cache and a fresh lookup can recover`() {
        val wlan = mockk<Network>()
        val first = InetAddress.getByName("10.0.0.1")
        val second = InetAddress.getByName("10.0.0.2")
        val cache = GoEAddressCache()
        val key = GoEAddressCache.Key("sample-ap", "000123")
        val reads = mutableListOf<InetAddress>()
        fun lookup(service: NsdServiceInfo): AndroidToolResult {
            return cache.readWithHint(key, stillAuthorized = { true }, resolve = {
                val evidence = GoEDiscoveryEvidence()
                val confirmed = evidence.chargerAddress(service, wlan, key.serial) { true }
                evidence.resolvedAddress(confirmed) ?: return evidence.failure()
            }) { address, _ ->
                reads.add(address)
                response(200, """{"sse":"000123","car":2}""").use { readGoEHttpResponse(it, key.serial, checkNotNull(address.hostAddress)) }
            }
        }

        for (serial in listOf(key.serial, null)) {
            for (pair in listOf(listOf(first, second), listOf(second, first))) {
                val result = lookup(chargerAnnouncement(wlan, serial = serial, addresses = pair))
                assertThat(reads).isEmpty()
                assertThat(cache.get(key)).isNull()
                assertThat((result as AndroidToolResult.Failure).reason).isEqualTo(Reason.GO_E_SERVICE_MISMATCH)
                assertThat(result.message).doesNotContain("10.0.0.")
            }
        }
        assertThat(lookup(chargerAnnouncement(wlan, addresses = listOf(second)))).isInstanceOf(AndroidToolResult.Success::class.java)
        assertThat(reads).containsExactly(second)
        assertThat(cache.get(key)).isEqualTo(second)
    }

    @Test
    fun `ambiguous addresses across updates exclude both a named fallback and later TXT confirmation`() {
        val wlan = mockk<Network>()
        val first = InetAddress.getByName("10.0.0.1")
        val second = InetAddress.getByName("10.0.0.2")
        val named = chargerAnnouncement(wlan, serial = null, addresses = listOf(first))
        for (serial in listOf("000123", null)) {
            val evidence = GoEDiscoveryEvidence()
            val update = chargerAnnouncement(wlan, serial = serial, addresses = listOf(second))
            assertThat(evidence.chargerAddress(named, wlan, "000123") { true }).isNull()
            assertThat(evidence.chargerAddress(update, wlan, "000123") { true }).isNull()
            assertThat(evidence.resolvedAddress()).isNull()
            val retry = chargerAnnouncement(wlan, addresses = listOf(first))
            assertThat(evidence.chargerAddress(retry, wlan, "000123") { true }).isNull()
            assertThat(evidence.failure().reason).isEqualTo(Reason.GO_E_SERVICE_MISMATCH)
            evidence.discoveryFailed(permissionDenied = true)
            assertThat(evidence.failure().reason).isEqualTo(Reason.PERMISSION_REQUIRED)
        }
    }

    @Test
    fun `a queued confirmation is discarded if a conflicting update arrived before selection`() {
        val wlan = mockk<Network>()
        val first = InetAddress.getByName("10.0.0.1")
        val second = InetAddress.getByName("10.0.0.2")
        val evidence = GoEDiscoveryEvidence()
        val confirmed = evidence.chargerAddress(chargerAnnouncement(wlan, addresses = listOf(first)), wlan, "000123") { true }
        assertThat(evidence.resolvedAddress(confirmed)).isEqualTo(first)
        val other = chargerAnnouncement(wlan, addresses = listOf(second), name = "Another service")
        assertThat(evidence.chargerAddress(other, wlan, "000123") { true }).isNull()
        assertThat(evidence.resolvedAddress(confirmed)).isNull()
    }

    @Test
    fun `a queued confirmation is invalid once the same service is lost or contradicts its serial`() {
        val wlan = mockk<Network>()
        val target = InetAddress.getByName("10.0.0.1")
        for (name in listOf("go-eCharger_000123", "Custom name")) {
            val evidence = GoEDiscoveryEvidence()
            val service = chargerAnnouncement(wlan, addresses = listOf(target), name = name)
            val confirmed = evidence.chargerAddress(service, wlan, "000123") { true }
            assertThat(evidence.resolvedAddress(confirmed)).isEqualTo(target)
            evidence.serviceLost(service)
            assertThat(evidence.resolvedAddress(confirmed)).isNull()
            assertThat(evidence.chargerAddress(service, wlan, "000123") { true }).isEqualTo(target)
            val conflict = chargerAnnouncement(wlan, serial = "000124", addresses = listOf(target), name = name)
            assertThat(evidence.chargerAddress(conflict, wlan, "000123") { true }).isNull()
            assertThat(evidence.resolvedAddress(confirmed)).isNull()
        }
    }

    @Test
    fun `a withdrawn name-only candidate no longer competes with a new address`() {
        val wlan = mockk<Network>()
        val first = InetAddress.getByName("10.0.0.1")
        val second = InetAddress.getByName("10.0.0.2")
        val evidence = GoEDiscoveryEvidence()
        val named = chargerAnnouncement(wlan, serial = null, addresses = listOf(first))
        assertThat(evidence.chargerAddress(named, wlan, "000123") { true }).isNull()
        evidence.serviceLost(named)
        val update = chargerAnnouncement(wlan, addresses = listOf(second))
        assertThat(evidence.chargerAddress(update, wlan, "000123") { true }).isEqualTo(second)
    }

    @Test
    fun `only distinct eligible addresses count for discovery`() {
        val wlan = mockk<Network>()
        val target = InetAddress.getByName("10.0.0.1")
        val addresses = listOf(InetAddress.getByName("::1"), target, InetAddress.getByName("192.0.2.1"), InetAddress.getByName("10.0.0.1"))
        val evidence = GoEDiscoveryEvidence()
        val named = chargerAnnouncement(wlan, serial = null, addresses = addresses)
        assertThat(evidence.chargerAddress(named, wlan, "000123") { it == target }).isNull()
        assertThat(evidence.resolvedAddress()).isEqualTo(target)
        val confirmed = chargerAnnouncement(wlan, addresses = addresses)
        assertThat(evidence.chargerAddress(confirmed, wlan, "000123") { it == target }).isEqualTo(target)
    }

    @Test
    fun `a later NSD update can confirm or invalidate a pending name fallback`() {
        val wlan = mockk<Network>()
        val address = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        val noTxt = chargerAnnouncement(wlan, serial = null, addresses = listOf(address))
        val update = chargerAnnouncement(wlan, addresses = listOf(address))
        val conflict = chargerAnnouncement(wlan, serial = "000124", addresses = listOf(address))
        val evidence = GoEDiscoveryEvidence()
        assertThat(evidence.chargerAddress(noTxt, wlan, "000123") { true }).isNull()
        assertThat(evidence.chargerAddress(conflict, wlan, "000123") { true }).isNull()
        assertThat(evidence.chargerAddress(noTxt, wlan, "000123") { true }).isNull()
        assertThat(evidence.resolvedAddress()).isNull()
        assertThat(evidence.failure().reason).isEqualTo(Reason.GO_E_DISCOVERY_SERIAL_MISMATCH)
        assertThat(evidence.chargerAddress(update, wlan, "000123") { true }).isEqualTo(address)

        val lost = GoEDiscoveryEvidence()
        assertThat(lost.chargerAddress(noTxt, wlan, "000123") { true }).isNull()
        lost.serviceLost(noTxt)
        assertThat(lost.resolvedAddress()).isNull()
        assertThat(lost.chargerAddress(noTxt, wlan, "000123") { true }).isNull()
        lost.discoveryFailed(permissionDenied = true)
        assertThat(lost.resolvedAddress()).isNull()
    }

    @Test
    fun `named fallback rejects contradictory manufacturer or type while complete TXT supports a custom name`() {
        val wlan = mockk<Network>()
        val address = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        for (attributes in listOf(mapOf("manufacturer" to "Other"), mapOf("devicetype" to "Other"), mapOf("manufacturer" to null))) {
            val service = chargerAnnouncement(wlan, serial = null, addresses = listOf(address), extraAttributes = attributes)
            val evidence = GoEDiscoveryEvidence()
            assertThat(evidence.chargerAddress(service, wlan, "000123") { error("Must reject before routing") }).isNull()
            assertThat(evidence.failure().reason).isEqualTo(Reason.GO_E_SERVICE_MISMATCH)
        }
        val normal = chargerAnnouncement(wlan, addresses = listOf(address), name = "Sample charger")
        assertThat(GoEDiscoveryEvidence().chargerAddress(normal, wlan, "000123") { it == address }).isEqualTo(address)
    }

    @Test
    fun `a conflicting identity rules out the same address only for this lookup`() {
        val cache = GoEAddressCache()
        val key = GoEAddressCache.Key("sample-ap", "000123")
        val previous = InetAddress.getByName("192.0.2.10")
        val next = InetAddress.getByName("192.0.2.11")
        val reads = mutableListOf<InetAddress>()
        var first = true
        fun lookup(resolved: InetAddress): AndroidToolResult = cache.readWithHint(key, stillAuthorized = { true }, resolve = { resolved }) { address, _ ->
            reads.add(address)
            val serial = if (first) "000124" else key.serial
            first = false
            response(200, """{"sse":"$serial","car":2}""").use { readGoEHttpResponse(it, key.serial, checkNotNull(address.hostAddress)) }
        }

        cache.remember(key, previous)
        assertThat(lookup(previous)).isEqualTo(goEFailure(Reason.GO_E_IDENTITY_MISMATCH))
        assertThat(reads).containsExactly(previous)
        assertThat(cache.get(key)).isNull()
        assertThat(lookup(previous)).isInstanceOf(AndroidToolResult.Success::class.java)
        reads.clear()
        first = true
        assertThat(lookup(next)).isInstanceOf(AndroidToolResult.Success::class.java)
        assertThat(reads).containsExactly(previous, next).inOrder()
        assertThat(cache.get(key)).isEqualTo(next)
    }

    @Test
    fun `a cached timeout permits a fresh read but still requires a matching serial`() {
        val cache = GoEAddressCache()
        val key = GoEAddressCache.Key("sample-ap", "000123")
        val address = InetAddress.getByName("192.0.2.10")
        for (serial in listOf("000124", "000123")) {
            cache.remember(key, address)
            var requests = 0
            val result = cache.readWithHint(key, stillAuthorized = { true }, resolve = { address }) { target, _ ->
                assertThat(target).isEqualTo(address)
                if (++requests == 1) {
                    goEFailure(Reason.GO_E_HTTP_TIMEOUT)
                } else {
                    response(200, """{"sse":"$serial","car":2}""").use { readGoEHttpResponse(it, key.serial, checkNotNull(target.hostAddress)) }
                }
            }
            assertThat(requests).isEqualTo(2)
            if (serial == key.serial) {
                assertThat(result).isInstanceOf(AndroidToolResult.Success::class.java)
                assertThat(cache.get(key)).isEqualTo(address)
            } else {
                assertThat(result).isEqualTo(goEFailure(Reason.GO_E_IDENTITY_MISMATCH))
                assertThat(cache.get(key)).isNull()
            }
        }
    }

    @Test
    fun `named fallback exposes and remembers a result only after HTTP confirms the approved serial`() = runTest {
        val wlan = mockk<Network>()
        val address = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        val service = chargerAnnouncement(wlan, serial = null, addresses = listOf(address))
        val evidence = GoEDiscoveryEvidence()
        assertThat(evidence.chargerAddress(service, wlan, "000123") { it == address }).isNull()
        val target = checkNotNull(evidence.resolvedAddress())
        val cache = GoEAddressCache()
        val key = GoEAddressCache.Key("sample-ap", "000123")
        suspend fun read(body: String) = cache.readWithHint(key, stillAuthorized = { true }, resolve = { target }) { _, _ ->
            response(200, body).use { readGoEHttpResponse(it, "000123", checkNotNull(target.hostAddress)) }
        }

        for (body in listOf("""{"car":2}""", """{"sse":"000124","car":2}""")) {
            val result = read(body)
            assertThat(result).isEqualTo(goEFailure(Reason.GO_E_IDENTITY_MISMATCH))
            assertThat(cache.get(key)).isNull()
        }
        val confirmed = read("""{"sse":"000123","car":2}""") as AndroidToolResult.Success
        assertThat(confirmed.payload["chargingState"]).isEqualTo(JsonPrimitive("charging"))
        assertThat(cache.get(key)).isEqualTo(target)
    }

    @Test
    fun `discovery reports rejected network or route and accepts only the checked address`() {
        val wlan = mockk<Network>()
        val otherNetwork = mockk<Network>()
        for (network in listOf(null, otherNetwork)) {
            val evidence = GoEDiscoveryEvidence()
            val service = chargerAnnouncement(network)
            assertThat(evidence.canResolve(service, wlan, "000123", atCapacity = false)).isFalse()
            assertThat(evidence.chargerAddress(service, wlan, "000123") { error("Must reject before routing") }).isNull()
            assertThat(evidence.failure().reason).isEqualTo(Reason.GO_E_DISCOVERY_NETWORK_MISMATCH)
            assertThat(evidence.failure().message).contains("approved Wi-Fi connection")
        }
        val evidence = GoEDiscoveryEvidence()
        val localAddress = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        val service = chargerAnnouncement(wlan, addresses = listOf(localAddress))
        assertThat(evidence.canResolve(service, wlan, "000123", atCapacity = false)).isTrue()
        assertThat(evidence.failure().reason).isEqualTo(Reason.GO_E_DISCOVERY_UNRESOLVED)
        assertThat(evidence.failure().message).contains("did not resolve")
        assertThat(evidence.chargerAddress(service, wlan, "000123") { false }).isNull()
        assertThat(evidence.failure().reason).isEqualTo(Reason.GO_E_SERVICE_MISMATCH)
        assertThat(evidence.failure().message).contains("directly reachable private IPv4 address")
        assertThat(evidence.failure().message).doesNotContain(localAddress.hostAddress)
        assertThat(evidence.chargerAddress(service, wlan, "000123") { it == localAddress }).isEqualTo(localAddress)
    }

    @Test
    fun `HTTP errors use closed categories and discard server and exception details`() {
        val privateMarker = "diagnostic-content-from-target.example"
        val results = mapOf(
            Reason.GO_E_HTTP_REJECTED to response(403, privateMarker).use { readGoEHttpResponse(it, "000123", "192.0.2.10") },
            Reason.GO_E_INVALID_RESPONSE to response(200, privateMarker).use { readGoEHttpResponse(it, "000123", "192.0.2.10") },
            Reason.GO_E_IDENTITY_MISMATCH to response(200, """{"sse":"000124","detail":"$privateMarker"}""").use {
                readGoEHttpResponse(it, "000123", "192.0.2.10")
            },
            Reason.GO_E_HTTP_UNREACHABLE to goEHttpFailure(IOException(privateMarker)),
            Reason.GO_E_HTTP_TIMEOUT to goEHttpFailure(SocketTimeoutException(privateMarker)),
        )
        results.forEach { (reason, result) ->
            val failure = result as AndroidToolResult.Failure
            assertThat(failure.reason).isEqualTo(reason)
            assertThat(failure.message).doesNotContain(privateMarker)
            assertThat(failure.message).doesNotContain("000124")
            assertThat(failure.message).doesNotContain("192.0.2.10")
        }
    }

    @Test
    fun `HTTP status keeps the successful payload and bounds the response body`() {
        response(200, """{"sse":"000123","car":2,"alw":true}""").use {
            val result = readGoEHttpResponse(it, "000123", "192.0.2.10") as AndroidToolResult.Success
            assertThat(result.payload["chargingState"]).isEqualTo(JsonPrimitive("charging"))
        }
        response(200, " ".repeat(8_193)).use {
            val result = readGoEHttpResponse(it, "000123", "192.0.2.10") as AndroidToolResult.Failure
            assertThat(result.reason).isEqualTo(Reason.GO_E_INVALID_RESPONSE)
        }
    }

    @Test
    fun `a repeated serial never proves identity even when the last value matches`() {
        for (fields in listOf(
            """"sse":"000124","sse":"000123"""",
            """"sse":"000123","sse":"000123"""",
            """"sse":null,"\u0073se":"000123"""",
            """"sse":"000123","sse":"000124","sse":"000123"""",
        )) {
            response(200, """{$fields,"car":2}""").use {
                assertThat(readGoEHttpResponse(it, "000123", "192.0.2.10")).isEqualTo(goEFailure(Reason.GO_E_IDENTITY_MISMATCH))
            }
        }
    }

    @Test
    fun `ambiguous readings are omitted independently of valid top level identity`() {
        val body = """{"sse":"000123","car":1,"car":2,"acu":16,"alw":true,"alw":false,"nrg":[1],"nrg":[2],"nested":{"sse":"000124"}}"""
        response(200, body).use {
            val result = readGoEHttpResponse(it, "000123", "192.0.2.10", telemetry = true) as AndroidToolResult.Success
            assertThat(result.payload["chargingState"]).isEqualTo(JsonPrimitive("unknown"))
            assertThat(result.payload["allowedCurrentAmps"]).isEqualTo(JsonPrimitive(16))
            assertThat(result.payload.keys).containsNoneOf("chargingAllowed", "telemetry")
        }
    }

    @Test
    fun `one escaped serial survives unrelated nested values and strings`() {
        val body = """{"nested":[{"sse":"000124"}],"note":"\"sse\":\"000124\"","\u0073se":"000123","car":2,"nrg":[1,2,3]}"""
        response(200, body).use {
            val result = readGoEHttpResponse(it, "000123", "192.0.2.10", telemetry = true) as AndroidToolResult.Success
            assertThat(result.payload["chargingState"]).isEqualTo(JsonPrimitive("charging"))
            assertThat(result.payload["telemetry"].toString()).contains("[1,2,3]")
        }
    }

    private fun chargerAnnouncement(
        wlan: Network?,
        serial: String? = "000123",
        httpPort: Int = 80,
        addresses: List<InetAddress> = emptyList(),
        name: String = "go-eCharger_000123",
        withIdentity: Boolean = true,
        extraAttributes: Map<String, String?> = emptyMap(),
    ) = mockk<NsdServiceInfo> {
        every { network } returns wlan
        every { serviceName } returns name
        every { attributes } returns buildMap<String, ByteArray?> {
            if (withIdentity) {
                put("manufacturer", "go-e".encodeToByteArray())
                put("devicetype", "go-eCharger_V4".encodeToByteArray())
            }
            serial?.let { put("serial", it.encodeToByteArray()) }
            extraAttributes.forEach { (key, value) -> put(key, value?.encodeToByteArray()) }
        }
        every { port } returns httpPort
        every { hostAddresses } returns addresses
    }

    private fun response(code: Int, body: String) = Response.Builder()
        .request(Request.Builder().url("http://example.test").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("Local status")
        .body(body.toResponseBody())
        .build()
}

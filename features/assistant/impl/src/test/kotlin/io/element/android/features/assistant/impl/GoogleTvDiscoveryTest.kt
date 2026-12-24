// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.google.common.truth.Truth.assertThat
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [33])
@Suppress("DEPRECATION")
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class GoogleTvDiscoveryTest : RobolectricTest() {
    private val wifi = mockk<Network>()
    private val other = mockk<Network>()
    private val caps = mockk<NetworkCapabilities>()
    private val cm = mockk<ConnectivityManager>(relaxUnitFun = true)
    private val nsd = mockk<NsdManager>(relaxUnitFun = true)
    private val default = slot<ConnectivityManager.NetworkCallback>()
    private val networks = slot<ConnectivityManager.NetworkCallback>()
    private val names = mutableListOf<List<String>>()
    private val errors = mutableListOf<TvStage>()
    private fun search() = GoogleTvDiscovery(cm, nsd, { _, result -> names.add(result) }, { errors.add(it) })

    init {
        every { cm.activeNetwork } returns wifi
        every { cm.allNetworks } returns arrayOf(wifi)
        every { cm.getNetworkCapabilities(any()) } returns caps
        every { caps.hasTransport(any()) } answers { firstArg<Int>() == NetworkCapabilities.TRANSPORT_WIFI }
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) } returns true
        every { cm.registerDefaultNetworkCallback(capture(default)) } just runs
        every { cm.registerNetworkCallback(any<NetworkRequest>(), capture(networks)) } just runs
    }

    private fun ad(name: String, source: Network? = wifi, type: String = "_androidtvremote2._tcp.") = NsdServiceInfo().apply {
        serviceName = name
        serviceType = type
        network = source
    }

    @Test
    fun onlyBrowseTheBoundNetworkAndFixedProfileWithoutResolving() {
        val run = search()
        run.start()
        default.captured.onAvailable(wifi)
        networks.captured.onCapabilitiesChanged(wifi, caps)
        run.onServiceFound(ad("TV", type = "._androidtvremote2._tcp.local."))
        run.onServiceFound(ad("TV"))
        run.onServiceFound(ad("Wrong", other))
        run.onServiceFound(ad("Missing", null))
        run.onServiceFound(ad("Wrong", type = "_openclaw-pair._tcp."))
        run.onServiceFound(ad("Spoof", type = "_androidtvremote2._tcp.local.example."))
        run.onServiceFound(ad("Fake\u202eTV"))
        run.onServiceFound(ad("Bad\nName"))
        run.onServiceFound(ad("X".repeat(64)))
        run.onServiceFound(ad("Ä".repeat(32)))
        run.onServiceLost(ad("TV", other))
        run.onServiceLost(ad("TV", type = "_http._tcp."))
        assertThat(names).containsExactly(listOf("TV"))
        run.onServiceLost(ad("TV"))
        run.stop()
        run.stop()
        run.onServiceFound(ad("late"))
        run.onDiscoveryStopped(GOOGLE_TV_SERVICE)
        assertThat(errors).isEmpty()
        assertThat(names).containsExactly(listOf("TV"), emptyList<String>()).inOrder()
        verify(exactly = 1) { nsd.discoverServices("_androidtvremote2._tcp.", NsdManager.PROTOCOL_DNS_SD, wifi, any(), run) }
        verify(exactly = 1) { nsd.stopServiceDiscovery(run) }
        confirmVerified(nsd)
        verify(exactly = 1) { cm.unregisterNetworkCallback(default.captured) }
        verify(exactly = 1) { cm.unregisterNetworkCallback(networks.captured) }
    }

    @Test
    fun multipleWifiCellularVpnAndMissingNetworkNeverStartDiscovery() {
        fun rejected() {
            val run = search()
            run.start()
            run.stop()
            assertThat(errors.removeLast()).isEqualTo(TvStage.WifiRequired)
        }
        every { cm.allNetworks } returns arrayOf(wifi, other)
        rejected()
        every { cm.allNetworks } returns arrayOf(wifi)
        every { caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) } returns true
        rejected()
        every { caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) } returns false
        every { caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } returns true
        rejected()
        every { cm.activeNetwork } returns null
        rejected()
        confirmVerified(nsd)
    }

    @Test
    fun networkRaceDuringRegistrationCannotStartDiscovery() {
        every { cm.activeNetwork } returnsMany listOf(wifi, other)
        val run = search()
        run.start()
        run.stop()
        assertThat(errors).containsExactly(TvStage.NetworkChanged)
        verify(exactly = 2) { cm.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) }
        confirmVerified(nsd)
    }

    @Test
    fun networkChangeAndLateCallbacksCannotReplaceANewSearch() {
        val first = search()
        first.start()
        val old = default.captured
        old.onLost(wifi)
        first.onServiceFound(ad("old"))
        first.stop()
        val second = search()
        second.start()
        second.onServiceFound(ad("new"))
        old.onAvailable(other)
        first.onServiceLost(ad("new"))
        networks.captured.onAvailable(other)
        second.onServiceFound(ad("too late"))
        second.stop()
        assertThat(errors).containsExactly(TvStage.NetworkChanged, TvStage.NetworkChanged)
        assertThat(names).containsExactly(listOf("new"))
    }

    private fun application(): Context {
        val app = mockk<Context>()
        every { app.applicationContext } returns app
        every { app.getSystemService(ConnectivityManager::class.java) } returns cm
        every { app.getSystemService(NsdManager::class.java) } returns nsd
        return app
    }

    @Test
    fun queuedAdvertisementCannotOutrunTheNetworkChangeCallback() = runBlocking {
        val app = application()
        every { nsd.discoverServices(GOOGLE_TV_SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, any(), any()) } answers {
            // The default has changed but Android hasn't delivered onLost yet.
            every { cm.activeNetwork } returns other
            every { cm.allNetworks } returns arrayOf(other)
            lastArg<NsdManager.DiscoveryListener>().onServiceFound(ad("Previous network"))
        }
        val states = mutableListOf<TvState>()
        withTimeout(5_000) {
            searchGoogleTv(localGoogleTv(app)) {
                states.add(it)
                if (it.stage == TvStage.Searching) default.captured.onLost(wifi)
            }
        }
        assertThat(states).containsExactly(TvState(TvStage.NetworkChanged))
        verify(exactly = 2) { cm.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) }
        verify(exactly = 1) { nsd.stopServiceDiscovery(any()) }
    }

    @Test
    fun aSecondWifiClearsPreviouslyVisibleNamesEvenBeforeOnAvailable() = runBlocking {
        val app = application()
        val listener = slot<NsdManager.DiscoveryListener>()
        every { nsd.discoverServices(GOOGLE_TV_SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, any(), capture(listener)) } answers {
            listener.captured.onServiceFound(ad("TV"))
        }
        val states = mutableListOf<TvState>()
        withTimeout(5_000) {
            searchGoogleTv(localGoogleTv(app)) {
                states.add(it)
                if (states.size == 1) {
                    every { cm.allNetworks } returns arrayOf(wifi, other)
                    listener.captured.onServiceFound(ad("Late TV"))
                } else if (it.stage == TvStage.Searching) {
                    networks.captured.onAvailable(other)
                }
            }
        }
        assertThat(states).containsExactly(TvState(TvStage.Searching, listOf("TV")), TvState(TvStage.NetworkChanged)).inOrder()
        verify(exactly = 2) { cm.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) }
        verify(exactly = 1) { nsd.stopServiceDiscovery(listener.captured) }
    }

    @Test
    fun androidFlowAlwaysUnregistersBothWatchesAfterDenialOrChange() = runBlocking {
        val app = application()
        for (denied in listOf(true, false)) {
            every { nsd.discoverServices(GOOGLE_TV_SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, any(), any()) } answers {
                if (denied) throw SecurityException()
                default.captured.onLost(wifi)
            }
            val states = mutableListOf<TvState>()
            withTimeout(5_000) {
                searchGoogleTv(localGoogleTv(app)) { states.add(it) }
            }
            assertThat(states.single()).isEqualTo(TvState(if (denied) TvStage.Permission else TvStage.NetworkChanged))
        }
        verify(exactly = 4) { cm.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) }
        verify(exactly = 1) { nsd.stopServiceDiscovery(any()) }
    }

    @Test
    fun alreadyRemovedListenerDoesNotPreventOtherCleanup() {
        val run = search()
        run.start()
        every { nsd.stopServiceDiscovery(run) } throws IllegalArgumentException()
        every { cm.unregisterNetworkCallback(networks.captured) } throws SecurityException()
        run.stop()
        run.stop()
        verify(exactly = 1) { cm.unregisterNetworkCallback(default.captured) }
        verify(exactly = 1) { nsd.stopServiceDiscovery(run) }
    }

    @Test
    fun boundedListAndPermissionFailure() {
        val run = search()
        run.start()
        repeat(30) { run.onServiceFound(ad("TV $it")) }
        assertThat(names.last()).hasSize(12)
        run.onServiceLost(ad("TV 1"))
        run.onServiceFound(ad("TV x"))
        assertThat(names.last()).contains("TV x")
        run.onStartDiscoveryFailed(GOOGLE_TV_SERVICE, NsdManager.FAILURE_PERMISSION_DENIED)
        run.onDiscoveryStopped(GOOGLE_TV_SERVICE)
        run.stop()
        assertThat(errors).containsExactly(TvStage.Permission)
    }

    @Test
    fun timeoutClosesTheBrowserAndLabelsLastResults() = runTest {
        val states = mutableListOf<TvState>()
        var stopped = false
        val source = flow {
            try {
                emit(listOf("TV"))
                awaitCancellation()
            } finally {
                stopped = true
            }
        }
        launch { searchGoogleTv(source) { states.add(it) } }
        advanceTimeBy(19_999)
        assertThat(stopped).isFalse()
        advanceTimeBy(1)
        runCurrent()
        assertThat(stopped).isTrue()
        assertThat(states).containsExactly(TvState(TvStage.Searching, listOf("TV")), TvState(TvStage.Finished, listOf("TV"))).inOrder()
    }

    @Test
    fun permissionFailureClearsNamesAndCancellationNeverReportsSuccess() = runTest {
        val states = mutableListOf<TvState>()
        searchGoogleTv(flow { emit(listOf("TV")); throw SecurityException() }) { states.add(it) }
        assertThat(states.last()).isEqualTo(TvState(TvStage.Permission))
        val job = launch { searchGoogleTv(flow { awaitCancellation() }) { states.add(it) } }
        runCurrent()
        job.cancel()
        job.join()
        assertThat(states).hasSize(2)
    }
}

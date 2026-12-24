// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.google.common.truth.Truth.assertThat
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.robolectric.annotation.Config
import java.net.InetAddress

@Suppress("DEPRECATION")
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SetupNsdTest : RobolectricTest() {
    private val wifi = mockk<Network>()
    private val manager = mockk<NsdManager>(relaxUnitFun = true)
    private val results = mutableListOf<List<String>>()
    private val search = NsdSearch(manager, { results.add(it.addresses) }, { error("Unexpected NSD failure") })
    private fun service(label: String) = NsdServiceInfo().apply {
        if (android.os.Build.VERSION.SDK_INT >= 33) network = wifi
        serviceName = label
        serviceType = "_openclaw-pair._tcp."
        host = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 42))
        port = 8443
    }

    @Test
    @Config(sdk = [35])
    fun wifiOnlyAndUnregisterEachListenerOnExit() {
        val callback = slot<NsdManager.ServiceInfoCallback>()
        every { manager.discoverServices(PAIR_SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, any(), search) } just runs
        every { manager.registerServiceInfoCallback(any<NsdServiceInfo>(), any(), capture(callback)) } just runs
        val node = service("temporary")
        search.start(wifi)
        verify(exactly = 1) { manager.discoverServices(PAIR_SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, any(), search) }
        search.onServiceFound(node)
        callback.captured.onServiceUpdated(node)
        assertThat(results.last()).containsExactly("10.0.0.42:8443")
        search.onServiceLost(node)
        assertThat(results.last()).isEmpty()
        search.stop()
        search.stop()
        callback.captured.onServiceUpdated(node)
        assertThat(results.last()).isEmpty()
        verify(exactly = 1) { manager.unregisterServiceInfoCallback(callback.captured) }
        verify(exactly = 1) { manager.stopServiceDiscovery(search) }
    }

    @Test
    @Config(sdk = [31])
    fun legacyResolutionIsSerialAndDropsCallbacksAfterLeaving() {
        val callbacks = mutableListOf<NsdManager.ResolveListener>()
        every { manager.resolveService(any(), capture(callbacks)) } just runs
        val first = service("first")
        val second = service("second")
        search.start(wifi)
        search.onServiceFound(first)
        search.onServiceFound(second)
        assertThat(callbacks).hasSize(1)
        search.onServiceLost(first)
        callbacks.first().onServiceResolved(first)
        assertThat(callbacks).hasSize(2)
        search.stop()
        callbacks.last().onServiceResolved(second)
        assertThat(results.flatten()).isEmpty()
        verify(exactly = 1) { manager.stopServiceDiscovery(search) }
    }

    @Test
    @Config(sdk = [35])
    fun wrongServiceOrTypeCannotReplaceOrRemoveTheAdvertisedEndpoint() {
        val callback = slot<NsdManager.ServiceInfoCallback>()
        every { manager.registerServiceInfoCallback(any<NsdServiceInfo>(), any(), capture(callback)) } just runs
        val node = service("first")
        search.start(wifi)
        search.onServiceFound(node)
        callback.captured.onServiceUpdated(node)
        callback.captured.onServiceUpdated(service("second").apply { port = 9111 })
        callback.captured.onServiceUpdated(service("first").apply { serviceType = "_http._tcp."; port = 9222 })
        search.onServiceLost(service("first").apply { serviceType = "_http._tcp." })
        search.stop()
        assertThat(results).containsExactly(listOf("10.0.0.42:8443"))
    }

    @Test
    @Config(sdk = [35])
    fun overlappingRunsAndReusedNamesKeepSeparateRegistrations() {
        val callbacks = mutableListOf<NsdManager.ServiceInfoCallback>()
        every { manager.registerServiceInfoCallback(any<NsdServiceInfo>(), any(), capture(callbacks)) } just runs
        val current = mutableListOf<List<String>>()
        val second = NsdSearch(manager, { current.add(it.addresses) }, { error("Unexpected failure") })
        search.start(wifi)
        search.onServiceFound(service("same"))
        second.start(wifi)
        second.onServiceFound(service("same"))
        search.stop()
        callbacks[1].onServiceUpdated(service("same").apply { port = 8555 })
        callbacks[0].onServiceUpdated(service("same"))
        search.onServiceLost(service("same"))
        second.onServiceLost(service("same"))
        second.onServiceFound(service("same"))
        callbacks[2].onServiceUpdated(service("same").apply { port = 8666 })
        callbacks[1].onServiceLost()
        callbacks[1].onServiceUpdated(service("same"))
        second.stop()
        assertThat(current).containsExactly(listOf("10.0.0.42:8555"), emptyList<String>(), listOf("10.0.0.42:8666")).inOrder()
        assertThat(results).isEmpty()
        verify(exactly = 3) { manager.unregisterServiceInfoCallback(any()) }
    }

    @Test
    @Config(sdk = [31])
    fun repeatedTerminalCallbackCannotCompleteTheNextLegacyResolution() {
        val callbacks = mutableListOf<NsdManager.ResolveListener>()
        every { manager.resolveService(any(), capture(callbacks)) } just runs
        search.start(wifi)
        listOf("first", "second", "third").forEach { search.onServiceFound(service(it)) }
        callbacks.first().onResolveFailed(service("first"), 0)
        callbacks.first().onServiceResolved(service("first"))
        assertThat(callbacks).hasSize(2)
        callbacks[1].onServiceResolved(service("second").apply { port = 8555 })
        callbacks[2].onServiceResolved(service("wrong").apply { port = 8666 })
        search.stop()
        assertThat(results).containsExactly(listOf("10.0.0.42:8555"))
    }

    @Test
    @Config(sdk = [35])
    fun sameInstanceNameOnAnotherNetworkCannotReplaceOrWithdrawAResult() {
        val foreign = mockk<Network>()
        val callback = slot<NsdManager.ServiceInfoCallback>()
        every { manager.registerServiceInfoCallback(any<NsdServiceInfo>(), any(), capture(callback)) } just runs
        val node = service("same").apply { network = wifi }
        val other = service("same").apply { network = foreign; port = 9111 }
        search.start(wifi)
        search.onServiceFound(node)
        callback.captured.onServiceUpdated(node)
        callback.captured.onServiceUpdated(other)
        search.onServiceLost(other)
        search.stop()
        assertThat(results).containsExactly(listOf("10.0.0.42:8443"))
    }

    @Test
    @Config(sdk = [31])
    fun differentLegacyInstanceIsNeverPublished() {
        val callback = slot<NsdManager.ResolveListener>()
        every { manager.resolveService(any(), capture(callback)) } just runs
        search.start(wifi)
        search.onServiceFound(service("first"))
        callback.captured.onServiceResolved(service("other"))
        search.stop()
        assertThat(results).isEmpty()
    }

    @Test
    @Config(sdk = [35])
    fun aSecondWifiCannotAddAnEndpointToTheCurrentSearch() {
        val other = mockk<Network>()
        val listeners = mutableListOf<NsdManager.ServiceInfoCallback>()
        every { manager.registerServiceInfoCallback(any<NsdServiceInfo>(), any(), capture(listeners)) } just runs
        val first = service("first").apply { network = wifi }
        val foreign = service("second").apply { network = other; port = 9111 }
        search.start(wifi)
        search.onServiceFound(first)
        listeners.single().onServiceUpdated(first)
        search.onServiceFound(foreign)
        listeners.drop(1).forEach { it.onServiceUpdated(foreign) }
        search.stop()
        assertThat(results.flatten()).doesNotContain("10.0.0.42:9111")
        assertThat(listeners).hasSize(1)
    }

    @Test
    @Config(sdk = [35])
    fun wifiLossOrReplacementEndsTheSearchEvenWhenNsdStillHasTheAddress() = runTest {
        val other = mockk<Network>()
        for (cause in listOf("lost", "replacement", "blocked")) {
            val cm = mockk<ConnectivityManager>(relaxUnitFun = true)
            val nsd = mockk<NsdManager>(relaxUnitFun = true)
            val request = slot<NetworkRequest>()
            val watch = slot<ConnectivityManager.NetworkCallback>()
            val discovery = slot<NsdManager.DiscoveryListener>()
            val service = slot<NsdManager.ServiceInfoCallback>()
            every { cm.registerNetworkCallback(capture(request), capture(watch)) } just runs
            every { nsd.discoverServices(PAIR_SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, any(), capture(discovery)) } just runs
            every { nsd.registerServiceInfoCallback(any<NsdServiceInfo>(), any(), capture(service)) } just runs
            val states = mutableListOf<SearchState>()
            val job = launch { searchNearby(nearbyAddresses(cm, nsd)) { states.add(it) } }
            testScheduler.runCurrent()
            assertThat(request.captured.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).isTrue()
            watch.captured.onAvailable(wifi)
            watch.captured.onAvailable(wifi)
            val entry = this@SetupNsdTest.service("one")
            discovery.captured.onServiceFound(entry)
            service.captured.onServiceUpdated(entry)
            watch.captured.onLost(other)
            testScheduler.runCurrent()
            val active = SearchState.Searching(listOf("10.0.0.42:8443"), wifi)
            assertThat(states).containsExactly(active)
            val result = states.single() as SearchState.Searching
            assertThat(result.networkFor("10.0.0.42:8443")).isSameInstanceAs(wifi)
            assertThat(result.networkFor("10.0.0.42:9443")).isNull()
            when (cause) {
                "lost" -> watch.captured.onLost(wifi)
                "replacement" -> watch.captured.onAvailable(other)
                "blocked" -> watch.captured.onBlockedStatusChanged(wifi, true)
            }
            watch.captured.onAvailable(wifi)
            service.captured.onServiceUpdated(entry)
            testScheduler.runCurrent()
            assertThat(job.isCompleted).isTrue()
            assertThat(states).containsExactly(active, SearchState.Unavailable).inOrder()
            verify(exactly = 1) { cm.unregisterNetworkCallback(watch.captured) }
            verify(exactly = 1) { nsd.unregisterServiceInfoCallback(service.captured) }
            verify(exactly = 1) { nsd.stopServiceDiscovery(discovery.captured) }
            verify(exactly = 1) { nsd.discoverServices(PAIR_SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, any(), any()) }
        }
    }

    @Test
    @Config(sdk = [31])
    fun lostWifiStopsPendingLegacyResolutionAndDropsItsLateResponse() {
        val listener = slot<NsdManager.ResolveListener>()
        val states = mutableListOf<SearchState>()
        val run = NsdSearch(manager, { states.add(it) }, { states.add(SearchState.Unavailable) })
        every { manager.resolveService(any(), capture(listener)) } just runs
        run.start(wifi)
        run.onServiceFound(service("legacy"))
        run.lost(wifi)
        listener.captured.onServiceResolved(service("legacy"))
        run.stop()
        assertThat(states).containsExactly(SearchState.Unavailable)
        verify(exactly = 1) { manager.stopServiceDiscovery(run) }
    }

    @Test
    @Config(sdk = [35])
    fun timeoutBeforeFirstWifiReleasesTheWatchAndIgnoresLaterAvailability() = runTest {
        val cm = mockk<ConnectivityManager>(relaxUnitFun = true)
        val watch = slot<ConnectivityManager.NetworkCallback>()
        every { cm.registerNetworkCallback(any<NetworkRequest>(), capture(watch)) } just runs
        val states = mutableListOf<SearchState>()
        searchNearby(nearbyAddresses(cm, manager)) { states.add(it) }
        watch.captured.onAvailable(wifi)
        assertThat(states).containsExactly(SearchState.Finished)
        verify(exactly = 1) { cm.unregisterNetworkCallback(watch.captured) }
        verify(exactly = 0) { manager.discoverServices(any(), any(), any<Network>(), any(), any()) }
    }

    @Test
    @Config(sdk = [35])
    fun anAnnouncementWithoutAnIdentifiableSourceIsIgnored() {
        search.start(wifi)
        search.onServiceFound(service("unbound").apply { network = null })
        search.stop()
        verify(exactly = 0) { manager.registerServiceInfoCallback(any<NsdServiceInfo>(), any(), any()) }
        assertThat(results).isEmpty()
    }

    @Test
    @Config(sdk = [33])
    fun aResolvedLegacyAddressOnAnotherNetworkNeverReachesThePicker() {
        val listeners = mutableListOf<NsdManager.ResolveListener>()
        every { manager.resolveService(any(), capture(listeners)) } just runs
        search.start(wifi)
        search.onServiceFound(service("first"))
        search.onServiceFound(service("second"))
        listeners.first().onServiceResolved(service("first").apply { network = mockk<Network>() })
        assertThat(results).isEmpty()
        listeners.last().onServiceResolved(service("second"))
        search.stop()
        assertThat(results).containsExactly(listOf("10.0.0.42:8443"))
    }

    @Test
    @Config(sdk = [35])
    fun registrationFailureDoesNotLeaveAWatchOrRetryOnTheReplacementWifi() = runTest {
        val cm = mockk<ConnectivityManager>(relaxUnitFun = true)
        val watch = slot<ConnectivityManager.NetworkCallback>()
        every { cm.registerNetworkCallback(any<NetworkRequest>(), capture(watch)) } just runs
        every { manager.discoverServices(PAIR_SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, any(), any()) } throws SecurityException()
        every { manager.stopServiceDiscovery(any()) } throws IllegalArgumentException()
        val states = mutableListOf<SearchState>()
        val job = launch { searchNearby(nearbyAddresses(cm, manager)) { states.add(it) } }
        testScheduler.runCurrent()
        watch.captured.onAvailable(wifi)
        watch.captured.onAvailable(mockk<Network>())
        testScheduler.runCurrent()
        assertThat(job.isCompleted).isTrue()
        assertThat(states).containsExactly(SearchState.Unavailable)
        verify(exactly = 1) { cm.unregisterNetworkCallback(watch.captured) }
        verify(exactly = 1) { manager.discoverServices(any(), any(), any<Network>(), any(), any()) }
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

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
import org.junit.Test
import org.robolectric.annotation.Config
import java.net.InetAddress

@Suppress("DEPRECATION")
class SetupNsdTest : RobolectricTest() {
    private val manager = mockk<NsdManager>(relaxUnitFun = true)
    private val results = mutableListOf<List<String>>()
    private val search = NsdSearch(manager, { results.add(it) }, { error("Unexpected NSD failure") })
    private fun service(label: String) = NsdServiceInfo().apply {
        serviceName = label
        serviceType = "_openclaw-pair._tcp."
        host = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 42))
        port = 8443
    }

    @Test
    @Config(sdk = [35])
    fun wifiOnlyAndUnregisterEachListenerOnExit() {
        val wifi = slot<NetworkRequest>()
        val callback = slot<NsdManager.ServiceInfoCallback>()
        every { manager.discoverServices(PAIR_SERVICE, NsdManager.PROTOCOL_DNS_SD, capture(wifi), any(), search) } just runs
        every { manager.registerServiceInfoCallback(any<NsdServiceInfo>(), any(), capture(callback)) } just runs
        val node = service("temporary")
        search.start()
        assertThat(wifi.captured.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).isTrue()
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
        search.start()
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
        search.start()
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
        val second = NsdSearch(manager, { current.add(it) }, { error("Unexpected failure") })
        search.start()
        search.onServiceFound(service("same"))
        second.start()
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
        search.start()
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
        val wifi = mockk<Network>()
        val foreign = mockk<Network>()
        val callback = slot<NsdManager.ServiceInfoCallback>()
        every { manager.registerServiceInfoCallback(any<NsdServiceInfo>(), any(), capture(callback)) } just runs
        val node = service("same").apply { network = wifi }
        val other = service("same").apply { network = foreign; port = 9111 }
        search.start()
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
        search.start()
        search.onServiceFound(service("first"))
        callback.captured.onServiceResolved(service("other"))
        search.stop()
        assertThat(results).isEmpty()
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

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
}

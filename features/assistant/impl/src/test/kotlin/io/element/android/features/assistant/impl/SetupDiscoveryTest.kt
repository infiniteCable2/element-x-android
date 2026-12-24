// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SetupDiscoveryTest {
    private val book = SetupCandidates()
    private val host = ip(10, 0, 0, 8)
    private fun ip(vararg octets: Int) = InetAddress.getByAddress(octets.map { it.toByte() }.toByteArray()) as Inet4Address

    @Test
    fun acceptsOnlyManualPrivateEndpointsAndNeverReusesAnAdvertisementIdentity() {
        assertThat(book.found("foreign", "_http._tcp.")).isNull()
        val key = checkNotNull(book.found("untrusted", "_openclaw-pair._tcp.local."))
        assertThat(book.found("untrusted", PAIR_SERVICE)).isNull()
        book.update(key, listOf(ip(127, 0, 0, 1), ip(169, 254, 1, 2), ip(8, 8, 8, 8)), 8443)
        assertThat(book.addresses()).isEmpty()
        book.update(key, listOf(host), 443)
        assertThat(book.addresses()).isEmpty()
        book.update(key, listOf(host, host), 8443)
        assertThat(book.addresses()).containsExactly("10.0.0.8:8443")
        val endpoint = SetupEndpoint.parse(book.addresses().single(), false)
        assertThat(endpoint.pin).isNull()
        assertThat(endpoint.session).isNull()
        book.lost("untrusted")
        val next = checkNotNull(book.found("untrusted", "._openclaw-pair._tcp"))
        book.update(key, listOf(host), 8443)
        assertThat(book.addresses()).isEmpty()
        book.update(next, listOf(host), 8444)
        assertThat(book.addresses()).containsExactly("10.0.0.8:8444")
    }

    @Test
    fun boundsDiscoveryAndDeduplicatesAliases() {
        repeat(12) {
            val token = checkNotNull(book.found("node$it", PAIR_SERVICE))
            book.update(token, listOf(host), 8443)
        }
        assertThat(book.found("overflow", PAIR_SERVICE)).isNull()
        book.lost("node0")
        assertThat(book.addresses()).containsExactly("10.0.0.8:8443")
    }

    @Test
    fun timeoutAndClosingRemoveListenersWithoutRetry() = runTest {
        var registered = 0
        var released = 0
        val observed = mutableListOf<SearchState>()
        val fake = flow {
            registered++
            try {
                emit(SearchState.Searching(listOf("10.0.0.8:8443")))
                awaitCancellation()
            } finally {
                released++
            }
        }
        searchNearby(fake) { observed.add(it) }
        assertThat(observed.last()).isEqualTo(SearchState.Finished)
        assertThat(testScheduler.currentTime).isEqualTo(20_000)
        val session = launch { searchNearby(fake) { observed.add(it) } }
        testScheduler.runCurrent()
        session.cancelAndJoin()
        assertThat(registered).isEqualTo(2)
        assertThat(released).isEqualTo(2)
        assertThat(observed.last()).isInstanceOf(SearchState.Searching::class.java)
    }

    @Test
    fun deniedNetworkDoesNotOfferCachedResults() = runTest {
        val observed = mutableListOf<SearchState>()
        searchNearby(flow { throw SecurityException() }) { observed.add(it) }
        assertThat(observed).containsExactly(SearchState.Unavailable)
    }
}

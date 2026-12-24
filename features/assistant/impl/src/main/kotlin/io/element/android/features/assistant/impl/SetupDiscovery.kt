// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.util.concurrent.Executor

internal const val PAIR_SERVICE = "_openclaw-pair._tcp."
internal const val LOCAL_SEARCH_MS = 20_000L
internal const val LOCAL_SEARCH_LIMIT = 12

private fun isPairService(type: String?) =
    type?.removePrefix(".")?.removeSuffix(".")?.removeSuffix(".local") == PAIR_SERVICE.dropLast(1)

private val NsdServiceInfo.sourceNetwork: Network?
    get() = if (Build.VERSION.SDK_INT >= 33) network else null

/** Keys only disambiguate NSD callbacks. Never display service names or read TXT data. */
internal class SetupCandidates {
    private val slots = mutableMapOf<String, Slot>()
    private class Slot(val token: Any, val network: Network?, var addresses: List<String> = emptyList())

    fun found(name: String, type: String, network: Network? = null): Any? {
        if (!isPairService(type)) return null
        if (name.length !in 1..63 || slots.size >= LOCAL_SEARCH_LIMIT || name in slots) return null
        return Any().also { slots[name] = Slot(it, network) }
    }

    fun lost(name: String, network: Network? = null): Any? {
        if (slots[name]?.network != network) return null
        return slots.remove(name)?.token
    }

    fun active(token: Any) = slots.values.any { it.token === token }

    fun update(token: Any, hosts: List<Inet4Address>, port: Int) {
        val slot = slots.values.firstOrNull { it.token === token } ?: return
        slot.addresses = hosts.take(4).mapNotNull { host ->
            val text = "${host.hostAddress}:$port"
            text.takeIf { runCatching { SetupEndpoint.parse(it, false) }.isSuccess }
        }
    }

    fun addresses() = slots.values.flatMap { it.addresses }.distinct().sorted().take(LOCAL_SEARCH_LIMIT)
}

internal sealed interface SearchState {
    data class Searching(val addresses: List<String> = emptyList(), private val network: Network? = null) : SearchState {
        fun networkFor(address: String): Network? = network?.takeIf { address in addresses }
    }
    data object Finished : SearchState
    data object Unavailable : SearchState
}

internal suspend fun searchNearby(
    results: Flow<SearchState.Searching>,
    show: (SearchState) -> Unit,
) {
    try {
        withTimeoutOrNull(LOCAL_SEARCH_MS) { results.collect { show(it) } }
        show(SearchState.Finished)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        show(SearchState.Unavailable)
    }
}

internal fun nearbyAddresses(context: Context): Flow<SearchState.Searching> = flow {
    val app = context.applicationContext
    val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
    val nsd = checkNotNull(app.getSystemService(NsdManager::class.java))
    emitAll(nearbyAddresses(cm, nsd))
}.map { result ->
    val neighbors = result.addresses.filter { address ->
        val endpoint = SetupEndpoint.parse(address, false)
        runCatching { requireWifiNeighbor(endpoint.ipv4()) }.isSuccess
    }
    result.copy(addresses = neighbors)
}.flowOn(Dispatchers.IO)

internal fun nearbyAddresses(cm: ConnectivityManager, nsd: NsdManager): Flow<SearchState.Searching> = callbackFlow {
    val search = NsdSearch(nsd, { trySend(it) }, { close(IllegalStateException("Discovery unavailable")) })
    val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
    val watch = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = search.start(network)
        override fun onLost(network: Network) = search.lost(network)
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (blocked) search.lost(network)
        }
    }
    cm.registerNetworkCallback(wifi, watch)
    awaitClose {
        search.stop()
        releaseCallback { cm.unregisterNetworkCallback(watch) }
    }
}.conflate()

private inline fun releaseCallback(unregister: () -> Unit) {
    try {
        unregister()
    } catch (_: RuntimeException) {
        // Android may already have removed this listener. Release the remaining registrations.
    }
}

internal class NsdSearch(
    private val nsd: NsdManager,
    private val publish: (SearchState.Searching) -> Unit,
    private val fail: () -> Unit,
) : NsdManager.DiscoveryListener {
    private val candidates = SetupCandidates()
    private val callbacks = mutableMapOf<Any, () -> Unit>()
    private val queued = linkedMapOf<Any, NsdServiceInfo>()
    private var resolving: Any? = null
    private var closed = false
    private val executor = Executor { it.run() }

    // Keep an attempt on its first Wi-Fi, even when a replacement uses the same addresses.
    private var selected: Network? = null

    @Synchronized
    fun start(wifi: Network) {
        if (closed || selected == wifi) return
        if (selected != null) return unavailable()
        selected = wifi
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                nsd.discoverServices(PAIR_SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, executor, this)
            } else {
                nsd.discoverServices(PAIR_SERVICE, NsdManager.PROTOCOL_DNS_SD, this)
            }
        } catch (_: RuntimeException) {
            unavailable()
        }
    }

    @Synchronized
    fun lost(network: Network) {
        if (network == selected) unavailable()
    }

    @Synchronized
    private fun unavailable() {
        if (closed) return
        stop()
        fail()
    }

    @Synchronized
    fun stop() {
        if (closed) return
        closed = true
        queued.clear()
        callbacks.values.toList().forEach { releaseCallback(it) }
        callbacks.clear()
        if (selected != null) releaseCallback { nsd.stopServiceDiscovery(this) }
    }

    override fun onDiscoveryStarted(type: String) = Unit
    override fun onDiscoveryStopped(type: String) = unavailable()
    override fun onStartDiscoveryFailed(type: String, code: Int) = unavailable()
    override fun onStopDiscoveryFailed(type: String, code: Int) = Unit

    @Synchronized
    override fun onServiceFound(info: NsdServiceInfo) {
        if (closed || selected == null) return
        if (Build.VERSION.SDK_INT >= 33 && info.network != selected) return
        val token = candidates.found(info.serviceName ?: return, info.serviceType ?: return, info.sourceNetwork) ?: return
        if (Build.VERSION.SDK_INT >= 34) {
            watch(token, info)
        } else {
            queued[token] = info
            next()
        }
    }

    @Synchronized
    override fun onServiceLost(info: NsdServiceInfo) {
        if (closed || !isPairService(info.serviceType)) return
        val token = candidates.lost(info.serviceName ?: return, info.sourceNetwork) ?: return
        queued.remove(token)
        callbacks.remove(token)?.let { releaseCallback(it) }
        publish(SearchState.Searching(candidates.addresses(), selected))
    }

    @Synchronized
    private fun update(token: Any, addresses: List<Inet4Address>, port: Int) {
        if (closed || !candidates.active(token)) return
        candidates.update(token, addresses, port)
        publish(SearchState.Searching(candidates.addresses(), selected))
    }

    private fun matches(info: NsdServiceInfo, answer: NsdServiceInfo): Boolean =
        answer.serviceName == info.serviceName && isPairService(answer.serviceType) &&
            info.sourceNetwork == answer.sourceNetwork

    @RequiresApi(34)
    private fun watch(token: Any, info: NsdServiceInfo) {
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                if (!matches(info, serviceInfo)) return
                update(token, serviceInfo.hostAddresses.filterIsInstance<Inet4Address>(), serviceInfo.port)
            }

            override fun onServiceLost() = update(token, emptyList(), 0)
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = update(token, emptyList(), 0)
            override fun onServiceInfoCallbackUnregistered() = Unit
        }
        callbacks[token] = { nsd.unregisterServiceInfoCallback(callback) }
        runCatching { nsd.registerServiceInfoCallback(info, executor, callback) }.onFailure { unavailable() }
    }

    // Older NSD stacks only allow one outstanding resolve. Late callbacks never reinsert a lost endpoint.
    @Synchronized
    @Suppress("DEPRECATION")
    private fun next() {
        if (closed || resolving != null || queued.isEmpty()) return
        val token = queued.keys.first()
        val info = queued.remove(token) ?: return
        resolving = token
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = complete(null)
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) = complete(serviceInfo)

            private fun complete(resolved: NsdServiceInfo?) = synchronized(this@NsdSearch) {
                if (closed || resolving !== token) return@synchronized
                resolving = null
                if (resolved != null && matches(info, resolved)) {
                    update(token, listOfNotNull(resolved.host as? Inet4Address), resolved.port)
                }
                next()
            }
        }
        runCatching { nsd.resolveService(info, listener) }.onFailure { unavailable() }
    }
}

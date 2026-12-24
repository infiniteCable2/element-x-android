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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor

internal const val GOOGLE_TV_SERVICE = "_androidtvremote2._tcp."
private val unsafeName = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]""")

internal enum class TvStage {
    Idle, Searching, Finished, Unsupported, Permission, WifiRequired, NetworkChanged, Unavailable,
}

internal data class TvState(val stage: TvStage, val names: List<String> = emptyList())
private class SearchStopped(val reason: TvStage) : Exception()

internal suspend fun searchGoogleTv(results: Flow<List<String>>, show: (TvState) -> Unit) {
    var names = emptyList<String>()
    try {
        withTimeoutOrNull(LOCAL_SEARCH_MS) {
            results.collect {
                names = it
                show(TvState(TvStage.Searching, it))
            }
        }
        show(TvState(TvStage.Finished, names))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (stop: SearchStopped) {
        show(TvState(stop.reason))
    } catch (_: SecurityException) {
        show(TvState(TvStage.Permission))
    } catch (_: Exception) {
        show(TvState(TvStage.Unavailable))
    }
}

private class TvSnapshot(val wifi: Network, val names: List<String>)

internal fun localGoogleTv(context: Context): Flow<List<String>> = flow {
    if (Build.VERSION.SDK_INT < 33) throw SearchStopped(TvStage.Unsupported)
    val app = context.applicationContext
    val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
    val nsd = checkNotNull(app.getSystemService(NsdManager::class.java))
    val snapshots = callbackFlow<TvSnapshot> {
        val search = GoogleTvDiscovery(cm, nsd, { wifi, names -> trySend(TvSnapshot(wifi, names)) }, { close(SearchStopped(it)) })
        try {
            search.start()
            awaitClose()
        } finally {
            search.stop()
        }
    }
    // NSD can deliver an old result before the connectivity callback. Check only the latest list, off the callback thread.
    snapshots.conflate().collect { result ->
        if (cm.singleWifi() != result.wifi) throw SearchStopped(TvStage.NetworkChanged)
        emit(result.names)
    }
}.flowOn(Dispatchers.IO).buffer(0)

private fun NetworkCapabilities.isWifi() =
    hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
        !hasTransport(NetworkCapabilities.TRANSPORT_VPN) && !hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
        !hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

// A one-shot check of Android's local network inventory, bracketed by callbacks for subsequent changes.
@Suppress("DEPRECATION")
private fun ConnectivityManager.singleWifi(): Network? {
    val active = activeNetwork ?: return null
    if (getNetworkCapabilities(active)?.isWifi() != true) return null
    return active.takeIf {
        allNetworks.filter { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }.singleOrNull() == active
    }
}

/** Browse only. Never resolve services, inspect TXT records or trust an advertisement as a device identity. */
@RequiresApi(33)
internal class GoogleTvDiscovery(
    private val cm: ConnectivityManager,
    private val nsd: NsdManager,
    private val publish: (Network, List<String>) -> Unit,
    private val fail: (TvStage) -> Unit,
) : NsdManager.DiscoveryListener {
    private val names = mutableSetOf<String>()
    @Volatile
    private var selected: Network? = null
    @Volatile
    private var closed = false
    private var watchingDefault = false
    private var watchingWifi = false
    private var discovering = false

    private inner class Watch : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network != selected) end(TvStage.NetworkChanged)
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network != selected || !caps.isWifi()) end(TvStage.NetworkChanged)
        }

        override fun onLost(network: Network) {
            if (network == selected) end(TvStage.NetworkChanged)
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (network == selected && blocked) end(TvStage.NetworkChanged)
        }
    }

    private val defaultWatch = Watch()
    private val wifiWatch = Watch()

    fun start() {
        check(selected == null && !closed)
        val wifi = cm.singleWifi() ?: return end(TvStage.WifiRequired)
        selected = wifi
        cm.registerDefaultNetworkCallback(defaultWatch)
        watchingDefault = true
        cm.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), wifiWatch)
        watchingWifi = true
        if (cm.singleWifi() != wifi) return end(TvStage.NetworkChanged)
        if (closed) return
        nsd.discoverServices(GOOGLE_TV_SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, Executor { it.run() }, this)
        discovering = true
    }

    @Synchronized
    private fun end(stage: TvStage) {
        if (closed) return
        closed = true
        fail(stage)
    }

    fun stop() {
        synchronized(this) {
            closed = true
            names.clear()
        }
        if (discovering) release { nsd.stopServiceDiscovery(this) }
        if (watchingWifi) release { cm.unregisterNetworkCallback(wifiWatch) }
        if (watchingDefault) release { cm.unregisterNetworkCallback(defaultWatch) }
        discovering = false
        watchingWifi = false
        watchingDefault = false
    }

    private inline fun release(unregister: () -> Unit) {
        try {
            unregister()
        } catch (_: RuntimeException) {
            // Android may already have removed this listener. Always release the remaining registrations.
        }
    }

    override fun onDiscoveryStarted(type: String) = Unit
    override fun onDiscoveryStopped(type: String) = end(TvStage.Unavailable)
    override fun onStartDiscoveryFailed(type: String, code: Int) {
        end(if (code == NsdManager.FAILURE_PERMISSION_DENIED) TvStage.Permission else TvStage.Unavailable)
    }
    override fun onStopDiscoveryFailed(type: String, code: Int) = end(TvStage.Unavailable)
    override fun onServiceFound(info: NsdServiceInfo) = change(info, true)
    override fun onServiceLost(info: NsdServiceInfo) = change(info, false)

    @Synchronized
    private fun change(info: NsdServiceInfo, found: Boolean) {
        val wifi = selected ?: return
        if (closed || info.network != wifi) return
        val type = info.serviceType?.lowercase()?.removePrefix(".")?.removeSuffix(".")?.removeSuffix(".local")
        if (type != GOOGLE_TV_SERVICE.dropLast(1)) return
        val name = info.serviceName ?: return
        if (name.isBlank() || name.length > 63 || name.toByteArray().size > 63 || unsafeName.containsMatchIn(name)) return
        if (found && names.size >= LOCAL_SEARCH_LIMIT) return
        val changed = if (found) names.add(name) else names.remove(name)
        if (changed) publish(wifi, names.sorted())
    }
}

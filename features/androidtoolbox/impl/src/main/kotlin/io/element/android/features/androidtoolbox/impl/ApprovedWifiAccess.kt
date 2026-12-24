/* SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial. */

package io.element.android.features.androidtoolbox.impl

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.location.LocationManagerCompat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.libraries.di.annotations.ApplicationContext
import io.element.android.libraries.preferences.api.store.AssistantWifiBand
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest

@SingleIn(AppScope::class)
@Inject
class ApprovedWifiAccess(@ApplicationContext private val context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val location = context.getSystemService(LocationManager::class.java)
    private val mutableConnection = MutableStateFlow<Connection?>(null)
    val connection = mutableConnection.asStateFlow()
    private val mutableActiveBand = MutableStateFlow<BandObservation?>(null)
    val activeBand = mutableActiveBand.asStateFlow()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var observers = 0
    private var associationId = 0L

    fun hasIdentityPermission() = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun isLocationEnabled() = location?.let(LocationManagerCompat::isLocationEnabled) == true

    @Synchronized
    fun observe(): AutoCloseable {
        if (Build.VERSION.SDK_INT >= 31 && observers++ == 0) register()
        return AutoCloseable {
            synchronized(this) {
                if (Build.VERSION.SDK_INT >= 31 && --observers == 0) unregister()
            }
        }
    }

    /** Request a fresh snapshot after a runtime permission or device location setting changes. */
    @Synchronized
    fun refresh() {
        if (Build.VERSION.SDK_INT < 31 || observers == 0) return
        unregister()
        register()
    }

    @RequiresApi(31)
    private fun register() {
        val manager = connectivity ?: return
        val observer = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onAvailable(network: Network) = update(this, network, null)

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val isWifi = capabilities.isWifi()
                val info = if (isWifi) capabilities.transportInfo as? WifiInfo else null
                val link = if (isWifi) Connection.from(network, info) else null
                // In MLO, WifiInfo.frequency may be for a different link than the association BSSID.
                val singleLink = info?.takeUnless { Build.VERSION.SDK_INT >= 33 && it.apMldMacAddress != null }
                update(this, network, link, band = singleLink?.let { wifiBand(it.frequency) })
            }

            override fun onLost(network: Network) = update(this, network, null, onlyIfCurrent = true)
        }
        callback = observer
        if (runCatching { manager.registerDefaultNetworkCallback(observer) }.isFailure) callback = null
    }

    private fun unregister() {
        val old = callback
        callback = null
        mutableConnection.value = null
        mutableActiveBand.value = null
        if (old != null) runCatching { connectivity?.unregisterNetworkCallback(old) }
    }

    @Synchronized
    private fun update(
        observer: ConnectivityManager.NetworkCallback,
        network: Network,
        value: Connection?,
        band: AssistantWifiBand? = null,
        onlyIfCurrent: Boolean = false,
    ) {
        if (observer !== callback || (onlyIfCurrent && mutableConnection.value?.network != network)) return
        // A fast A to B to A switch can be conflated by StateFlow. Keep an association only while it is continuous.
        val previous = mutableConnection.value
        val current = when {
            value == null -> null
            previous != null && previous.network == value.network && previous.accessPoint == value.accessPoint -> previous
            else -> value.copy(associationId = ++associationId)
        }
        mutableConnection.value = current
        mutableActiveBand.value = if (band != null && current?.accessPoint != null) BandObservation(current, band) else null
    }

    fun current(): Connection? {
        val snapshot = mutableConnection.value ?: return null
        val manager = connectivity ?: return null
        return snapshot.takeIf {
            hasIdentityPermission() && isLocationEnabled() && manager.activeNetwork == it.network &&
                manager.getNetworkCapabilities(it.network)?.isWifi() == true && mutableConnection.value === snapshot
        }
    }

    data class Connection internal constructor(
        val network: Network,
        val accessPoint: AccessPoint?,
        internal val associationId: Long = 0L,
    ) {
        internal companion object {
            @RequiresApi(31)
            fun from(network: Network, wifi: WifiInfo?): Connection {
                val label = wifi?.ssid?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && it != WifiManager.UNKNOWN_SSID }
                val key = if (label == null || wifi == null) null else wifiAccessPointKey(wifi.networkId, wifi.bssid, wifi.currentSecurityType, label)
                return Connection(network, if (key != null && label != null) AccessPoint(key, label) else null)
            }
        }
    }

    data class AccessPoint(val key: String, val label: String)

    // Kept outside Connection so a radio-band update cannot revoke an approved connection.
    data class BandObservation(val connection: Connection, val band: AssistantWifiBand)
}

internal fun wifiBand(frequencyMhz: Int) = when (frequencyMhz) {
    in 2412..2484 -> AssistantWifiBand.GHZ_2_4
    in 5160..5885 -> AssistantWifiBand.GHZ_5
    5935, in 5955..7115 -> AssistantWifiBand.GHZ_6
    in 58320..70200 -> AssistantWifiBand.GHZ_60
    else -> null
}

private fun NetworkCapabilities.isWifi() = hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
    hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)

private val bssidPattern = Regex("([0-9a-f]{2}:){5}[0-9a-f]{2}")
private val allowedSecurity = setOf(
    WifiInfo.SECURITY_TYPE_PSK,
    WifiInfo.SECURITY_TYPE_SAE,
    WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE,
    WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT,
)

@OptIn(ExperimentalStdlibApi::class)
internal fun wifiAccessPointKey(profile: Int, bssid: String?, security: Int, ssid: String): String? {
    val ap = bssid?.lowercase() ?: return null
    if (profile < 0 || security !in allowedSecurity || !bssidPattern.matches(ap) ||
        ap == "02:00:00:00:00:00" || ap == "00:00:00:00:00:00" || ap.take(2).toInt(16) % 2 != 0
    ) return null
    // Android can reassign the numeric profile ID when it reloads saved networks.
    return MessageDigest.getInstance("SHA-256").digest("$ap/$security/$ssid".encodeToByteArray()).toHexString()
}

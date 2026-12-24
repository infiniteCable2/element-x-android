/* SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial. */

package io.element.android.features.androidtoolbox.impl

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AndroidToolResult.Reason
import io.element.android.libraries.di.annotations.ApplicationContext
import io.openclaw.devices.network.DnsSdTxt
import io.openclaw.devices.network.plugin.goe.GoEChargeOperations
import io.openclaw.devices.network.plugin.goe.GoEChargerProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.time.TimeSource

/** Each read stays on the default Wi-Fi network on which it started. */
@SingleIn(AppScope::class)
@Inject
class GoEChargerNetwork(
    @ApplicationContext private val context: Context,
    val wifi: ApprovedWifiAccess,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val addresses = GoEAddressCache()
    private var activeCall: Call? = null

    fun isSupported() = Build.VERSION.SDK_INT >= 34 && context.getSystemService(NsdManager::class.java) != null

    fun hasPermission() = Build.VERSION.SDK_INT < 37 ||
        context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    internal fun isCurrent(link: Binding) = hasPermission() && wifi.current() == link.connection

    private fun isLocalAddress(network: Network, address: InetAddress): Boolean {
        if (address !is Inet4Address || !address.isSiteLocalAddress) return false
        val properties = connectivity?.getLinkProperties(network) ?: return false
        return properties.linkAddresses.none { it.address == address } && properties.routes.any { route ->
            !route.hasGateway() && route.destination.prefixLength in 8..30 && route.destination.contains(address)
        }
    }

    internal fun availabilityFailure(): AndroidToolResult.Failure? = when {
        !isSupported() -> goEFailure(Reason.UNSUPPORTED)
        !hasPermission() || !wifi.hasIdentityPermission() -> goEFailure(Reason.PERMISSION_REQUIRED)
        wifi.current()?.accessPoint == null -> goEFailure(Reason.GO_E_WIFI_UNAVAILABLE)
        else -> null
    }

    internal suspend fun read(link: Binding, authorized: suspend () -> Boolean, telemetry: Boolean = false): AndroidToolResult {
        if (Build.VERSION.SDK_INT < 34) return goEFailure(Reason.UNSUPPORTED)
        val accessPoint = link.connection.accessPoint ?: return goEFailure(Reason.GO_E_WIFI_UNAVAILABLE)
        if (!authorized()) return goEFailure(Reason.NOT_AUTHORIZED)
        if (!isCurrent(link)) return availabilityFailure() ?: goEFailure(Reason.GO_E_WIFI_CHANGED)
        val key = GoEAddressCache.Key(accessPoint.key, link.serial)
        return addresses.readWithHint(
            key,
            stillAuthorized = { authorized() && isCurrent(link) },
            resolve = {
                if (!authorized()) return goEFailure(Reason.NOT_AUTHORIZED)
                if (!isCurrent(link)) return availabilityFailure() ?: goEFailure(Reason.GO_E_WIFI_CHANGED)
                val nsd = context.getSystemService(NsdManager::class.java) ?: return goEFailure(Reason.UNSUPPORTED)
                val evidence = GoEDiscoveryEvidence()
                val resolved = try {
                    withTimeoutOrNull(DISCOVERY_TIMEOUT_MS) { discover(nsd, link, evidence).firstOrNull() }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: SecurityException) {
                    return goEFailure(Reason.PERMISSION_REQUIRED)
                } catch (_: IllegalArgumentException) {
                    return goEFailure(Reason.GO_E_DISCOVERY_FAILED)
                } catch (_: IllegalStateException) {
                    return goEFailure(Reason.GO_E_DISCOVERY_FAILED)
                }
                evidence.resolvedAddress(resolved) ?: return evidence.failure()
            },
        ) { address, timeout -> readAt(link, address, timeout, authorized, telemetry) }
    }

    private suspend fun readAt(
        link: Binding,
        address: InetAddress,
        timeout: Long,
        authorized: suspend () -> Boolean,
        telemetry: Boolean,
    ): AndroidToolResult {
        if (!isLocalAddress(link.network, address)) return goEFailure(Reason.GO_E_SERVICE_MISMATCH)
        val ip = address.hostAddress ?: return goEFailure(Reason.GO_E_SERVICE_MISMATCH)
        if (!authorized()) return goEFailure(Reason.NOT_AUTHORIZED)
        if (!isCurrent(link)) return availabilityFailure() ?: goEFailure(Reason.GO_E_WIFI_CHANGED)
        val client = localClient(link, address, timeout)
        val path = if (telemetry) GoEChargerProfile.TELEMETRY_PATH else GoEChargerProfile.STATUS_PATH
        val call = client.newCall(Request.Builder().url("http://$DEVICE_HOST$path").header("Accept", "application/json").get().build())
        try {
            synchronized(this) {
                if (!isCurrent(link)) return availabilityFailure() ?: goEFailure(Reason.GO_E_WIFI_CHANGED)
                if (activeCall != null) return goEFailure(Reason.NOT_AVAILABLE)
                activeCall = call
            }
            return call.readStatus(link.serial, ip, telemetry)
        } finally {
            synchronized(this) { if (activeCall === call) activeCall = null }
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    internal suspend fun performOnVerifiedCharger(
        link: Binding,
        authorized: suspend () -> Boolean,
        operation: suspend (InetAddress) -> AndroidToolResult,
    ): AndroidToolResult {
        if (Build.VERSION.SDK_INT < 34) return goEFailure(Reason.UNSUPPORTED)
        return when (val initial = read(link, authorized)) {
            is AndroidToolResult.Failure -> initial
            is AndroidToolResult.Success -> {
                val address = (initial.payload["address"] as? JsonPrimitive)?.content
                    ?: return goEFailure(Reason.GO_E_INVALID_RESPONSE)
                operation(InetAddresses.parseNumericAddress(address))
            }
        }
    }

    internal suspend fun requestLocal(
        link: Binding,
        address: InetAddress,
        request: LocalRequest,
        authorized: suspend () -> Boolean,
    ): GoEJsonResult {
        if (!authorized() || !isCurrent(link)) return GoEJsonResult.Failed(goEFailure(Reason.NOT_AUTHORIZED))
        if (!isLocalAddress(link.network, address)) return GoEJsonResult.Failed(goEFailure(Reason.GO_E_SERVICE_MISMATCH))
        val builder = localClientBuilder(link, address, HTTP_TIMEOUT_MS)
        if (request == LocalRequest.Stop) {
            val used = AtomicBoolean()
            builder.addNetworkInterceptor { chain ->
                if (!used.compareAndSet(false, true) || !isCurrent(link) || !isLocalAddress(link.network, address)) {
                    throw IOException("Charger stop request is no longer valid")
                }
                chain.proceed(chain.request())
            }
        }
        val client = builder.build()
        try {
            val call = client.newCall(Request.Builder().url("http://$DEVICE_HOST${request.path}").header("Accept", "application/json").build())
            synchronized(this) {
                if (!isCurrent(link)) return GoEJsonResult.Failed(goEFailure(Reason.GO_E_WIFI_CHANGED))
                if (activeCall != null) return GoEJsonResult.Failed(goEFailure(Reason.NOT_AVAILABLE))
                activeCall = call
            }
            return try {
                if (!authorized() || !isCurrent(link)) return GoEJsonResult.Failed(goEFailure(Reason.NOT_AUTHORIZED))
                call.readGoEJson(GoEChargerProfile.MAX_STATUS_BYTES)
            } finally {
                synchronized(this) { if (activeCall === call) activeCall = null }
            }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private fun localClient(link: Binding, address: InetAddress, timeout: Long) = localClientBuilder(link, address, timeout).build()

    private fun localClientBuilder(link: Binding, address: InetAddress, timeout: Long) = goEHttpClient(timeout)
        .socketFactory(link.network.socketFactory)
        .dns { host -> if (host == DEVICE_HOST) listOf(address) else throw UnknownHostException() }

    internal enum class LocalRequest(val path: String) {
        HistoryExport(GoEChargeOperations.HISTORY_STATUS_PATH),
        StopStatus(GoEChargeOperations.STOP_STATUS_PATH),
        Stop(GoEChargeOperations.STOP_PATH),
    }

    @RequiresApi(34)
    private fun discover(nsd: NsdManager, link: Binding, evidence: GoEDiscoveryEvidence) = callbackFlow<InetAddress> {
        val callbacks = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
        val executor = context.mainExecutor
        fun unregister(name: String) { callbacks.remove(name)?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } } }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                evidence.discoveryFailed(errorCode == NsdManager.FAILURE_PERMISSION_DENIED)
                close()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(service: NsdServiceInfo) {
                evidence.serviceLost(service)
                unregister(service.serviceName)
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                val atCapacity = callbacks.size >= 24
                if (service.serviceName in callbacks || !evidence.canResolve(service, link.network, link.serial, atCapacity)) return
                val callback = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        if (callbacks[service.serviceName] !== this) return
                        callbacks.remove(service.serviceName)
                        evidence.discoveryFailed(errorCode == NsdManager.FAILURE_PERMISSION_DENIED)
                    }
                    override fun onServiceInfoCallbackUnregistered() = Unit
                    override fun onServiceLost() {
                        if (callbacks[service.serviceName] === this) evidence.serviceLost(service)
                    }
                    override fun onServiceUpdated(info: NsdServiceInfo) {
                        if (callbacks[service.serviceName] !== this) return
                        evidence.chargerAddress(info, link.network, link.serial) { isLocalAddress(link.network, it) }?.let { trySend(it) }
                    }
                }
                callbacks[service.serviceName] = callback
                runCatching { nsd.registerServiceInfoCallback(service, executor, callback) }.onFailure { error ->
                    callbacks.remove(service.serviceName)
                    evidence.discoveryFailed(error is SecurityException)
                }
            }
        }
        nsd.discoverServices(GoEChargerProfile.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, link.network, executor, listener)
        awaitClose {
            executor.execute {
                runCatching { nsd.stopServiceDiscovery(listener) }
                callbacks.keys.toList().forEach(::unregister)
            }
        }
    }

    internal class Binding(val serial: String, val connection: ApprovedWifiAccess.Connection) {
        val network get() = connection.network
    }
}

internal fun validGoESerial(value: String) = value.trim().takeIf(GoEChargerProfile::isDeviceKey)

internal fun goEStatus(data: JsonObject, serial: String, address: String, telemetry: Boolean = false): JsonObject? {
    val reportedSerial = (data["sse"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (!GoEChargerProfile.confirmsIdentity(serial, reportedSerial)) return null
    val state = (data["car"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    val allowed = (data["alw"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    val amps = (data["acu"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 0..32 }
    return buildJsonObject {
        put("device", "go-e Charger")
        put("address", address)
        put("chargingState", when (state) {
            1 -> "idle"
            2 -> "charging"
            3 -> "waitingForCar"
            4 -> "complete"
            5 -> "error"
            else -> "unknown"
        })
        allowed?.let { put("chargingAllowed", it) }
        amps?.let { put("allowedCurrentAmps", it) }
        if (telemetry) {
            val extras = data.filter { (key, value) -> key in GoEChargerProfile.TELEMETRY_FIELDS && validTelemetry(value) }
            if (extras.isNotEmpty()) put("telemetry", JsonObject(extras))
        }
    }
}

private fun validTelemetry(value: JsonElement): Boolean = when (value) {
    is JsonPrimitive -> validTelemetryPrimitive(value)
    is JsonArray -> value.size <= 32 && value.all { it is JsonPrimitive && validTelemetryPrimitive(it) }
    else -> false
}

private fun validTelemetryPrimitive(value: JsonPrimitive): Boolean = when {
    value == JsonNull -> false
    value.isString -> value.content.length <= 160
    value.booleanOrNull != null -> true
    else -> value.doubleOrNull?.isFinite() == true
}

private suspend fun Call.readStatus(serial: String, address: String, telemetry: Boolean): AndroidToolResult = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { continuation.resume(goEHttpFailure(e)) }
        override fun onResponse(call: Call, response: Response) {
            val result = response.use { readGoEHttpResponse(it, serial, address, telemetry) }
            continuation.resume(result)
        }
    })
}

internal fun readGoEHttpResponse(response: Response, serial: String, address: String, telemetry: Boolean = false): AndroidToolResult {
    val data = when (val result = readGoEJsonResponse(response, GoEChargerProfile.MAX_STATUS_BYTES)) {
        is GoEJsonResult.Failed -> return result.error
        is GoEJsonResult.Received -> result.data
    }
    val status = goEStatus(data, serial, address, telemetry) ?: return goEFailure(Reason.GO_E_IDENTITY_MISMATCH)
    return AndroidToolResult.Success(status)
}

internal fun goEHttpFailure(error: IOException) =
    goEFailure(if (error is InterruptedIOException) Reason.GO_E_HTTP_TIMEOUT else Reason.GO_E_HTTP_UNREACHABLE)

internal fun goEHttpClient(timeout: Long) = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .callTimeout(timeout, TimeUnit.MILLISECONDS)

/** Addresses are hints after a verified status read, and have the lifetime of this app process. */
internal class GoEAddressCache {
    data class Key(val approvedAccessPoint: String, val serial: String)

    private val addresses = LinkedHashMap<Key, InetAddress>(8, 0.75f, true)

    @Synchronized
    fun get(key: Key): InetAddress? = addresses[key]

    @Synchronized
    fun remember(key: Key, address: InetAddress) {
        addresses[key] = address
        if (addresses.size > 8) addresses.remove(addresses.keys.first())
    }

    @Synchronized
    fun remove(key: Key) {
        addresses.remove(key)
    }

    inline fun readWithHint(
        key: Key,
        stillAuthorized: () -> Boolean,
        resolve: () -> InetAddress,
        read: (InetAddress, Long) -> AndroidToolResult,
    ): AndroidToolResult {
        val lookupStarted = TimeSource.Monotonic.markNow()
        val cached = get(key)
        var rejectedAddress: InetAddress? = null
        if (cached != null) {
            val result = read(cached, CACHED_HTTP_TIMEOUT_MS)
            if (result is AndroidToolResult.Success) return result
            remove(key)
            if (result is AndroidToolResult.Failure && result.reason == Reason.GO_E_IDENTITY_MISMATCH) {
                rejectedAddress = cached
            }
        }
        val httpBudget = (HTTP_TIMEOUT_MS - lookupStarted.elapsedNow().inWholeMilliseconds).coerceAtLeast(1)
        val address = resolve()
        // Stale DNS-SD can point back to the device that just failed the serial check.
        if (address == rejectedAddress) return goEFailure(Reason.GO_E_IDENTITY_MISMATCH)
        val result = read(address, httpBudget)
        if (result is AndroidToolResult.Success && stillAuthorized()) remember(key, address)
        return result
    }
}

internal class GoEDiscoveryEvidence {
    @Volatile private var denied = false
    @Volatile private var failed = false
    @Volatile private var issue: Issue? = null
    @Volatile private var candidate: Candidate? = null
    private var sawNamedSerialConflict = false

    private data class Candidate(val serviceName: String, val address: InetAddress, val confirmed: Boolean)

    // A queued TXT result may already have been superseded. Only use a name alone after the discovery window.
    fun resolvedAddress(confirmed: InetAddress? = null): InetAddress? {
        val current = candidate ?: return null
        if (denied || (confirmed != null && (!current.confirmed || confirmed != current.address))) return null
        return current.address
    }

    fun serviceLost(info: NsdServiceInfo) {
        if (candidate?.serviceName == info.serviceName) candidate = null
    }

    fun canResolve(service: NsdServiceInfo, network: Network, serial: String, atCapacity: Boolean): Boolean {
        val namedTarget = GoEChargerProfile.instanceKey(service.serviceName) == serial
        if (service.network != network) {
            if (namedTarget) record(Issue.NETWORK)
            return false
        }
        if (atCapacity) {
            if (namedTarget) record(Issue.CAPACITY)
            return false
        }
        if (namedTarget) record(Issue.UNRESOLVED)
        return true
    }

    fun chargerAddress(info: NsdServiceInfo, network: Network, serial: String, isLocalAddress: (InetAddress) -> Boolean): InetAddress? {
        val txt = DnsSdTxt.capture(info.attributes)
        val observation = GoEChargerProfile.inspect(info.serviceName, info.port, txt, serial)
        val previous = candidate
        if (previous?.serviceName == info.serviceName) candidate = null
        if (info.network != network) {
            if (observation.claimsTarget()) record(Issue.NETWORK)
            return null
        }
        val useName = when (checkNotNull(observation.match())) {
            GoEChargerProfile.Match.OTHER_DEVICE -> return null
            GoEChargerProfile.Match.SERIAL_CONFLICT -> {
                if (observation.namedTarget()) sawNamedSerialConflict = true
                record(Issue.SERIAL_MISMATCH)
                return null
            }
            GoEChargerProfile.Match.SERVICE_MISMATCH -> {
                record(Issue.SERVICE)
                return null
            }
            GoEChargerProfile.Match.NAME_FALLBACK -> true
            GoEChargerProfile.Match.IDENTIFIED -> false
        }
        if (issue == Issue.AMBIGUOUS || (useName && sawNamedSerialConflict)) return null
        // All eligible addresses seen in this lookup must agree, including earlier name-only announcements.
        var address: InetAddress? = null
        for (host in info.hostAddresses) {
            if (!isLocalAddress(host)) continue
            val expected = address ?: previous?.address
            if (expected != null && expected != host) {
                candidate = null
                record(Issue.AMBIGUOUS)
                return null
            }
            address = host
        }
        if (address == null) {
            record(Issue.ADDRESS)
            return null
        }
        candidate = Candidate(info.serviceName, address, confirmed = !useName)
        if (!useName) return address
        record(Issue.SERIAL_MISSING)
        return null
    }

    fun discoveryFailed(permissionDenied: Boolean) {
        if (permissionDenied) denied = true else failed = true
    }

    fun failure(): AndroidToolResult.Failure {
        val candidateIssue = issue
        return when {
            denied -> goEFailure(Reason.PERMISSION_REQUIRED)
            failed && (candidateIssue == null || candidateIssue == Issue.UNRESOLVED) -> goEFailure(Reason.GO_E_DISCOVERY_FAILED)
            candidateIssue != null -> AndroidToolResult.Failure(candidateIssue.reason, candidateIssue.message)
            else -> goEFailure(Reason.GO_E_DISCOVERY_TIMEOUT)
        }
    }

    // Discovery and resolution callbacks run on the main executor; only the final snapshot is read by the caller.
    private fun record(next: Issue) {
        val previous = issue
        if (previous == null || next > previous) issue = next
    }

    private enum class Issue(val reason: Reason, val message: String) {
        UNRESOLVED(Reason.GO_E_DISCOVERY_UNRESOLVED, "Android found the expected go-e service name but did not resolve its details in time."),
        CAPACITY(Reason.GO_E_DISCOVERY_FAILED, "Android reached the discovery limit before resolving the expected go-e service."),
        NETWORK(Reason.GO_E_DISCOVERY_NETWORK_MISMATCH, "Android did not associate the expected go-e announcement with the approved Wi-Fi connection."),
        SERIAL_MISSING(Reason.GO_E_DISCOVERY_SERIAL_MISSING, "The expected go-e service did not supply a TXT serial number."),
        SERIAL_MISMATCH(Reason.GO_E_DISCOVERY_SERIAL_MISMATCH, "The expected go-e service supplied an invalid, repeated or conflicting TXT serial number."),
        SERVICE(Reason.GO_E_SERVICE_MISMATCH, "The approved charger announced an unexpected HTTP port or TXT device information."),
        ADDRESS(Reason.GO_E_SERVICE_MISMATCH, "The approved charger did not announce a directly reachable private IPv4 address."),
        AMBIGUOUS(Reason.GO_E_SERVICE_MISMATCH, "The approved charger announced more than one eligible local IPv4 address."),
    }
}

internal fun goEFailure(reason: Reason) = AndroidToolResult.Failure(reason, when (reason) {
    Reason.UNSUPPORTED -> "Local charger discovery is unavailable on this phone."
    Reason.PERMISSION_REQUIRED -> "Android permission to identify the Wi-Fi access point and use the local network is required."
    Reason.NOT_AUTHORIZED -> "The charger read is no longer authorised."
    Reason.GO_E_WIFI_UNAVAILABLE -> "The charger read requires an identifiable secured Wi-Fi connection without VPN."
    Reason.GO_E_WIFI_NOT_APPROVED -> "The current Wi-Fi access point is not approved in Element."
    Reason.GO_E_WIFI_CHANGED -> "The Wi-Fi connection changed during the charger read."
    Reason.GO_E_DEVICE_NOT_APPROVED -> "The requested go-e charger is not approved in Element."
    Reason.GO_E_TARGET_REQUIRED -> "Select one approved go-e charger using its device key."
    Reason.GO_E_DISCOVERY_FAILED -> "Android could not complete local service discovery."
    Reason.GO_E_DISCOVERY_TIMEOUT -> "The approved charger was not discovered within the search window."
    Reason.GO_E_SERVICE_MISMATCH -> "The charger announcement did not meet the local service requirements."
    Reason.GO_E_HTTP_TIMEOUT -> "The local charger API did not respond within the HTTP time limit."
    Reason.GO_E_HTTP_UNREACHABLE -> "The local charger API could not be reached."
    Reason.GO_E_HTTP_REJECTED -> "The local charger API did not accept the status request."
    Reason.GO_E_INVALID_RESPONSE -> "The local charger API did not return a readable status object."
    Reason.GO_E_IDENTITY_MISMATCH -> "The charger API response did not confirm the approved device identity."
    Reason.GO_E_STOP_DECLINED -> "The user declined the charging stop in Element."
    Reason.GO_E_CONFIRMATION_EXPIRED -> "Element could not confirm the charging stop. Unlock the phone and respond to the confirmation before it expires."
    Reason.GO_E_HISTORY_UNAVAILABLE -> "The charging history is unavailable from the go-e export service."
    else -> "The local charger read is unavailable."
})

private const val DISCOVERY_TIMEOUT_MS = 4_000L
private const val HTTP_TIMEOUT_MS = 4_000L
private const val CACHED_HTTP_TIMEOUT_MS = 750L
// This local hostname is used with the pinned mDNS address and Android's existing .local cleartext policy.
private const val DEVICE_HOST = "go-echarger.local"

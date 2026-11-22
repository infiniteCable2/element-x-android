/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.libraries.di.annotations.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import kotlin.coroutines.resume
import kotlin.math.round

@ContributesIntoSet(AppScope::class)
class DeviceLocationToolModule @Inject constructor(
    @ApplicationContext private val context: Context,
) : AndroidToolModule {
    override val capability = AndroidToolCapabilities.LOCATION
    override val definitions = listOf(
        AndroidToolDefinition(
            "location.get",
            "Read this phone's location once. Android controls location permission and precision. Returns coordinates, accuracy and measurement time.",
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("maxAgeMs", integerParameter(0, 60_000))
                    put("timeoutMs", integerParameter(1_000, 10_000))
                    put("desiredAccuracy", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { accuracyOptions.forEach { add(JsonPrimitive(it)) } })
                    })
                })
            },
        ),
    )

    override fun isAvailable(launcher: AndroidToolLauncher) = context.getSystemService(LocationManager::class.java) != null

    override suspend fun execute(
        command: String,
        params: JsonObject,
        launcher: AndroidToolLauncher,
        grants: suspend () -> Set<String>,
    ): AndroidToolResult {
        val maxAge = if ("maxAgeMs" in params) params.integer("maxAgeMs", 0..60_000) ?: return invalid() else 15_000L
        val timeout = if ("timeoutMs" in params) params.integer("timeoutMs", 1_000..10_000) ?: return invalid() else 6_000L
        val desired = (params["desiredAccuracy"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (params.keys.any { it !in parameterKeys } || ("desiredAccuracy" in params && desired !in accuracyOptions)) return invalid()
        val permission = AndroidLocationPermission.read(context)
        if (permission == AndroidLocationPermission.None) return permissionRequired()
        val manager = context.getSystemService(LocationManager::class.java) ?: return unavailable("Android location is unavailable.")
        if (!LocationManagerCompat.isLocationEnabled(manager)) return unavailable("Location services are turned off on this phone.")
        val candidates = if (permission == AndroidLocationPermission.Approximate) approximateProviders else preciseProviders
        val provider = try {
            candidates.firstOrNull { LocationManagerCompat.hasProvider(manager, it) && manager.isProviderEnabled(it) }
        } catch (_: SecurityException) {
            return permissionRequired()
        } ?: return unavailable("No location provider is enabled for the precision Android granted.")
        val current = grants()
        if (current.isEmpty()) {
            return AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AUTHORIZED, "The location request is no longer authorized.")
        }
        val initiallyPrecise = desired != "coarse" && AndroidToolCapabilities.LOCATION_PRECISE in current &&
            permission == AndroidLocationPermission.Precise
        suspend fun mayDisclosePrecise() = AndroidToolCapabilities.LOCATION_PRECISE in grants() &&
            AndroidLocationPermission.read(context) == AndroidLocationPermission.Precise
        val startedAt = SystemClock.elapsedRealtimeNanos()
        val location = try {
            withTimeoutOrNull(timeout) { readLocation(manager, provider) }
        } catch (_: SecurityException) {
            return permissionRequired()
        }
        if (AndroidLocationPermission.read(context) == AndroidLocationPermission.None) return permissionRequired()
        if (location == null) return unavailable("No current location fix was available in time.")
        if (grants().isEmpty()) return AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AUTHORIZED, "Location access was revoked.")
        val ageNs = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
        val stale = if (maxAge == 0L) location.elapsedRealtimeNanos < startedAt else ageNs / 1_000_000L > maxAge
        if (ageNs < 0 || stale) return unavailable("The phone returned a location older than requested.")
        val precise = initiallyPrecise && mayDisclosePrecise()
        return AndroidToolResult.Success(
            payload = buildJsonObject {
                put("lat", if (precise) location.latitude else round(location.latitude * 100) / 100)
                put("lon", if (precise) location.longitude else round(location.longitude * 100) / 100)
                if (location.hasAccuracy() || !precise) {
                    put("accuracyMeters", if (precise) location.accuracy.toDouble() else maxOf(location.accuracy.toDouble(), 1_000.0))
                }
                put("isPrecise", precise)
                put("timestamp", Instant.ofEpochMilli(location.time).toString())
            },
            canDisclose = { AndroidLocationPermission.read(context) != AndroidLocationPermission.None && (!precise || mayDisclosePrecise()) },
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun readLocation(manager: LocationManager, provider: String): Location? = suspendCancellableCoroutine { continuation ->
        val cancellation = CancellationSignal()
        continuation.invokeOnCancellation { cancellation.cancel() }
        // execute checks Android permission before this call and rechecks before disclosure.
        LocationManagerCompat.getCurrentLocation(manager, provider, cancellation, ContextCompat.getMainExecutor(context)) {
            continuation.resume(it)
        }
    }

    private companion object {
        val parameterKeys = setOf("maxAgeMs", "timeoutMs", "desiredAccuracy")
        val accuracyOptions = listOf("coarse", "balanced", "precise")
        val approximateProviders = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER)
        val preciseProviders = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)

        fun invalid() = AndroidToolResult.Failure(AndroidToolResult.Reason.INVALID_PARAMS, "Invalid location request parameters.")
        fun unavailable(message: String) = AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AVAILABLE, message)
        fun permissionRequired() = AndroidToolResult.Failure(
            AndroidToolResult.Reason.PERMISSION_REQUIRED,
            "Android did not allow location access for this request. Check Element's location permission.",
        )

        fun JsonObject.integer(key: String, range: IntRange) =
            (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in range.first.toLong()..range.last.toLong() }

        fun integerParameter(minimum: Int, maximum: Int) = buildJsonObject {
            put("type", "integer")
            put("minimum", minimum)
            put("maximum", maximum)
        }
    }
}

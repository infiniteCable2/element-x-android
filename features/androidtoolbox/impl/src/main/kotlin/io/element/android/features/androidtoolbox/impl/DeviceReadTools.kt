/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities as Capabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.libraries.di.annotations.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@ContributesIntoSet(AppScope::class)
class DeviceStatusToolModule @Inject constructor(@ApplicationContext private val context: Context) : AndroidToolModule {
    override val capability = Capabilities.DEVICE
    override val definitions = listOf(AndroidToolDefinition(
        "device.status", "Battery and network", parameterSchema(), requiresForeground = false,
        activityLabel = R.string.screen_assistant_toolbox_device_status,
    ))
    override fun isAvailable(launcher: AndroidToolLauncher) = true

    override suspend fun execute(command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>): AndroidToolResult {
        if (params.isNotEmpty()) return invalidToolParameters()
        if (grants().isEmpty()) return unavailableToolConsent()
        val battery = context.getSystemService(BatteryManager::class.java)
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val active = connectivity?.activeNetwork
        val network = active?.let { connectivity?.getNetworkCapabilities(it) }
        return AndroidToolResult.Success(buildJsonObject {
            put("source", "android_system")
            put("observedAtMs", System.currentTimeMillis())
            battery?.let {
                it.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { percent -> percent in 0..100 }?.let { percent ->
                    put("batteryPercent", percent)
                }
                put("charging", it.isCharging)
            }
            if (connectivity != null) put("connected", active != null)
            if (network != null) {
                put("internetValidated", network.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                put("transports", JsonArray(transports.mapNotNull { (id, name) -> JsonPrimitive(name).takeIf { network.hasTransport(id) } }))
            }
        }) { grants().isNotEmpty() }
    }

    private companion object {
        val transports = listOf(
            NetworkCapabilities.TRANSPORT_WIFI to "wifi", NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
            NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet", NetworkCapabilities.TRANSPORT_VPN to "vpn",
        )
    }
}

@Inject
class ToolboxDeviceSensors(@ApplicationContext private val context: Context) {
    internal fun manager(): SensorManager? = context.getSystemService(SensorManager::class.java)

    internal suspend fun sample(manager: SensorManager, sensor: Sensor, axes: Int): FloatArray? {
        val result = CompletableDeferred<FloatArray>()
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor != sensor || event.values.size < axes || result.isCompleted) return
                val sample = event.values.copyOf(axes)
                if (sample.all { it.isFinite() }) result.complete(sample)
            }

            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
        }
        if (!manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)) return null
        return try {
            withTimeoutOrNull(1_200) { result.await() }
        } finally {
            manager.unregisterListener(listener)
        }
    }
}

@ContributesIntoSet(AppScope::class)
class DeviceSensorToolModule @Inject constructor(private val reader: ToolboxDeviceSensors) : AndroidToolModule {
    override val capability = Capabilities.DEVICE
    override val definitions = listOf(sensorDefinition(sensors.keys))
    override fun isAvailable(launcher: AndroidToolLauncher) = true

    override fun catalogDefinition(definition: AndroidToolDefinition, launcher: AndroidToolLauncher, grants: Set<String>): AndroidToolDefinition? {
        val manager = reader.manager() ?: return null
        val allowed = sensors.filterValues { it.grant in grants && manager.getDefaultSensor(it.type) != null }.keys
        return allowed.takeIf { it.isNotEmpty() }?.let(::sensorDefinition)
    }

    private fun sensorDefinition(kinds: Set<String>) = AndroidToolDefinition(
        "device.sensors.read", "Approved sensor",
        parameterSchema(mapOf("sensor" to buildJsonObject {
            put("type", "string")
            put("enum", JsonArray(kinds.map(::JsonPrimitive)))
        }), "sensor"),
        requiresForeground = false,
        activityLabel = R.string.screen_tool_activity_device_sensors_read,
    )

    override suspend fun execute(command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>): AndroidToolResult {
        val kind = (params["sensor"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return invalidToolParameters()
        val spec = sensors[kind]?.takeIf { params.size == 1 } ?: return invalidToolParameters()
        if (spec.grant !in grants()) return unavailableToolConsent()
        val manager = reader.manager() ?: return missingSensor()
        val device = manager.getDefaultSensor(spec.type) ?: return missingSensor()
        val values = reader.sample(manager, device, spec.axes) ?: return failure(AndroidToolResult.Reason.NOT_AVAILABLE, "No sensor reading is available.")
        if (spec.grant !in grants()) return unavailableToolConsent()
        return AndroidToolResult.Success(buildJsonObject {
            put("source", "android_sensor")
            put("observedAtMs", System.currentTimeMillis())
            put("sensor", kind)
            if (spec.axes == 1) {
                put("value", values[0])
            } else {
                put("coordinateSystem", "android_device_axes")
                put("axes", buildJsonObject {
                    put("x", values[0])
                    put("y", values[1])
                    put("z", values[2])
                })
            }
            put("unit", spec.unit)
        }) { spec.grant in grants() }
    }

    private fun missingSensor() = failure(AndroidToolResult.Reason.UNSUPPORTED, "This sensor is unavailable on the phone.")

    private data class SensorSpec(val type: Int, val unit: String, val grant: String, val axes: Int = 1)

    private companion object {
        val sensors = linkedMapOf(
            "light" to SensorSpec(Sensor.TYPE_LIGHT, "lx", Capabilities.DEVICE_LIGHT),
            "pressure" to SensorSpec(Sensor.TYPE_PRESSURE, "hPa", Capabilities.DEVICE_PRESSURE),
            "linear_acceleration" to SensorSpec(Sensor.TYPE_LINEAR_ACCELERATION, "m/s²", Capabilities.DEVICE_ACCELERATION, 3),
            "gyroscope" to SensorSpec(Sensor.TYPE_GYROSCOPE, "rad/s", Capabilities.DEVICE_GYROSCOPE, 3),
        )
    }
}

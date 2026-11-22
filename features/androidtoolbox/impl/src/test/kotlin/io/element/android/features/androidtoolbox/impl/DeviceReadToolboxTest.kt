/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Bundle
import android.service.notification.StatusBarNotification
import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities as Capabilities
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.MatrixNodeCarrier
import io.element.android.features.androidtoolbox.test.RecordingAndroidToolLauncher
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantToolApp
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.tests.testutils.testCoroutineDispatchers
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test

class DeviceReadToolboxTest : RobolectricTest() {
    private val launcher = RecordingAndroidToolLauncher()

    @Test
    fun `device status distinguishes zero battery and disconnected network`() = runTest {
        val battery = mockk<BatteryManager> {
            every { getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } returns 0
            every { isCharging } returns true
        }
        val network = mockk<ConnectivityManager> { every { activeNetwork } returns null }
        val context = mockk<Context> {
            every { getSystemService(BatteryManager::class.java) } returns battery
            every { getSystemService(ConnectivityManager::class.java) } returns network
        }
        val toolbox = DefaultAndroidToolbox(setOf(DeviceStatusToolModule(context)), testCoroutineDispatchers())
        val result = toolbox.execute("device.status", JsonObject(emptyMap()), launcher) { setOf(Capabilities.DEVICE, "device.status") }
            as AndroidToolResult.Success
        assertThat(result.payload["batteryPercent"]).isEqualTo(JsonPrimitive(0))
        assertThat(result.payload["charging"]).isEqualTo(JsonPrimitive(true))
        assertThat(result.payload["connected"]).isEqualTo(JsonPrimitive(false))
        assertThat(result.payload["internetValidated"]).isNull()
    }

    @Test
    fun `sensors require the individual grant and reaffirm it before delivery`() = runTest {
        val light = mockk<Sensor>()
        val manager = mockk<SensorManager> { every { getDefaultSensor(Sensor.TYPE_LIGHT) } returns light }
        val reader = mockk<ToolboxDeviceSensors> {
            every { manager() } returns manager
            coEvery { sample(manager, light, 1) } returns floatArrayOf(22f)
        }
        val toolbox = DefaultAndroidToolbox(setOf(DeviceSensorToolModule(reader)), testCoroutineDispatchers())
        val params = buildJsonObject { put("sensor", "light") }
        var grants = setOf(Capabilities.DEVICE, "device.sensors.read", Capabilities.DEVICE_PRESSURE)
        val denied = toolbox.execute("device.sensors.read", params, launcher) { grants } as AndroidToolResult.Failure
        assertThat(denied.reason).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        coVerify(exactly = 0) { reader.sample(any(), any(), any()) }
        grants = grants + Capabilities.DEVICE_LIGHT
        val reading = toolbox.execute("device.sensors.read", params, launcher) { grants } as AndroidToolResult.Success
        assertThat(reading.payload["unit"]).isEqualTo(JsonPrimitive("lx"))
        assertThat(reading.payload["value"]).isEqualTo(JsonPrimitive(22f))
        val canDisclose = checkNotNull(reading.canDisclose)
        assertThat(canDisclose()).isTrue()
        grants = grants - Capabilities.DEVICE_LIGHT
        assertThat(canDisclose()).isFalse()
        coVerify(exactly = 1) { reader.sample(manager, light, 1) }
    }

    @Test
    fun `sensor listener is removed on sample and timeout`() = runTest {
        val sensor = mockk<Sensor>()
        val event = SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(1)
        event.sensor = sensor
        event.values[0] = 4f
        val manager = mockk<SensorManager>()
        val reader = ToolboxDeviceSensors(mockk())
        every { manager.registerListener(any(), sensor, SensorManager.SENSOR_DELAY_NORMAL) } answers {
            firstArg<SensorEventListener>().onSensorChanged(event)
            true
        }
        justRun { manager.unregisterListener(any<SensorEventListener>()) }
        assertThat(reader.sample(manager, sensor, 1)?.single()).isEqualTo(4f)
        every { manager.registerListener(any(), sensor, SensorManager.SENSOR_DELAY_NORMAL) } returns true
        assertThat(reader.sample(manager, sensor, 1)).isNull()
        verify(exactly = 2) { manager.unregisterListener(any<SensorEventListener>()) }
    }

    @Test
    fun `vector measurements use all device axes and distinguish unavailable hardware`() = runTest {
        val gyro = mockk<Sensor>()
        val manager = mockk<SensorManager> {
            every { getDefaultSensor(Sensor.TYPE_GYROSCOPE) } returns gyro
            every { getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) } returns null
        }
        val reader = mockk<ToolboxDeviceSensors> {
            every { manager() } returns manager
            coEvery { sample(manager, gyro, 3) } returns floatArrayOf(1.25f, -2.5f, 3.75f)
        }
        val toolbox = DefaultAndroidToolbox(setOf(DeviceSensorToolModule(reader)), testCoroutineDispatchers())
        val command = "device.sensors.read"
        val grants = setOf(Capabilities.DEVICE, command, Capabilities.DEVICE_ACCELERATION, Capabilities.DEVICE_GYROSCOPE)
        val reading = toolbox.execute(command, buildJsonObject { put("sensor", "gyroscope") }, launcher) { grants } as AndroidToolResult.Success
        assertThat(reading.payload["unit"]).isEqualTo(JsonPrimitive("rad/s"))
        assertThat(reading.payload["coordinateSystem"]).isEqualTo(JsonPrimitive("android_device_axes"))
        assertThat(reading.payload["axes"]?.jsonObject?.values).containsExactly(JsonPrimitive(1.25f), JsonPrimitive(-2.5f), JsonPrimitive(3.75f)).inOrder()
        val missing = toolbox.execute(command, buildJsonObject { put("sensor", "linear_acceleration") }, launcher) { grants } as AndroidToolResult.Failure
        assertThat(missing.reason).isEqualTo(AndroidToolResult.Reason.UNSUPPORTED)
    }

    @Test
    fun `large multibyte notification and calendar lists fit their actual result carrier`() {
        for ((field, source, count) in listOf(Triple("items", "android_notification", 8), Triple("events", "android_calendar_provider", 40))) {
            val entries = List(count) { index -> buildJsonObject {
                put("postedAtMs", index)
                put("title", "界".repeat(240))
                put(if (field == "items") "text" else "location", "😀".repeat(120))
            } }
            val bounded = entries.withinToolboxResultBudget()
            assertThat(bounded.size).isLessThan(count)
            assertThat(bounded.size).isGreaterThan(0)
            val carrier = MatrixNodeCarrier("!sample:example.org", { 0 })
            carrier.open()
            val frame = carrier.frame(buildJsonObject {
                put("type", "req")
                put("id", "00000000-0000-4000-8000-000000000001")
                put("method", "node.invoke.result")
                put("params", buildJsonObject {
                    put("id", "sample-request")
                    put("nodeId", "sample-node")
                    put("ok", true)
                    put("payload", buildJsonObject {
                        put("source", source)
                        put("observedAtMs", 1_800_000_000_000L)
                        put("truncated", true)
                        put(field, bounded)
                    })
                })
            })
            assertThat(frame.toByteArray(Charsets.UTF_8).size).isLessThan(12 * 1024)
        }
    }

    @Test
    fun `notification reading gates package and rechecks its own listener lease`() = runTest {
        val category = Capabilities.NOTIFICATIONS
        val command = "android.notifications.read"
        val app = AssistantToolApp("allowed", "example.allowed", setOf(command))
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!sample:example.org"), voiceEnabled = true,
            toolApps = mapOf(category to listOf(app)))
        val selection = MutableStateFlow<AssistantChat?>(chat)
        val preferences = mockk<AppPreferencesStore> { every { getAssistantChatFlow() } returns selection }
        val context = mockk<Context> {
            every { packageName } returns "example.element"
            every { getSystemService(NotificationManager::class.java) } returns mockk {
                every { isNotificationListenerAccessGranted(any()) } answers { firstArg<android.content.ComponentName>().className ==
                    ToolboxAppNotificationListener::class.java.name }
            }
        }
        val foreign = mockk<StatusBarNotification> { every { packageName } returns "example.allowed.copy" }
        val allowed = mockk<StatusBarNotification> {
            every { packageName } returns app.packageName
            every { postTime } returns 1000L
            every { notification } returns Notification().apply {
                extras = Bundle().apply {
                    putString(Notification.EXTRA_TITLE, "Sample title")
                    putString("arbitrary.extra", "Hidden")
                }
            }
        }
        val listener = mockk<ToolboxAppNotificationListener> { every { activeNotifications } returns arrayOf(foreign, allowed) }
        val store = ToolboxAppNotifications(context)
        val toolbox = DefaultAndroidToolbox(setOf(AppNotificationToolModule(store, AndroidToolTargets(context, preferences))), testCoroutineDispatchers())
        val grants = setOf(category, command)
        val disconnected = toolbox.execute(command, JsonObject(emptyMap()), launcher) { grants } as AndroidToolResult.Failure
        assertThat(disconnected.reason).isEqualTo(AndroidToolResult.Reason.NOT_AVAILABLE)
        store.attach(listener)
        val reading = toolbox.execute(command, JsonObject(emptyMap()), launcher) { grants } as AndroidToolResult.Success
        assertThat(reading.payload["items"]?.jsonArray?.single()?.jsonObject?.keys).containsExactly("postedAtMs", "title")
        verify(exactly = 0) { foreign.notification }
        verify(exactly = 0) { foreign.postTime }
        val canDisclose = checkNotNull(reading.canDisclose)
        assertThat(canDisclose()).isTrue()
        store.detach(listener)
        store.attach(listener)
        assertThat(canDisclose()).isFalse()
    }
}

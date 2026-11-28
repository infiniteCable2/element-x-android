/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AndroidToolSession
import io.element.android.features.androidtoolbox.api.OpenClawNodeTools
import io.element.android.features.androidtoolbox.test.RecordingAndroidToolLauncher
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.tests.testutils.testCoroutineDispatchers
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.Executor
import java.util.function.Consumer

class DeviceLocationToolModuleTest : RobolectricTest() {
    private val manager = mockk<LocationManager> {
        every { isLocationEnabled } returns true
        every { hasProvider(any()) } returns false
        every { hasProvider(LocationManager.FUSED_PROVIDER) } returns true
        every { isProviderEnabled(LocationManager.FUSED_PROVIDER) } returns true
    }
    private var fine = true
    private var coarse = true
    private var background = false
    private val context = mockk<Context> {
        every { getSystemService(LocationManager::class.java) } returns manager
        every { mainExecutor } returns Executor { it.run() }
        every { checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) } answers { permission(fine) }
        every { checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) } answers { permission(coarse) }
        every { checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) } answers { permission(background) }
    }
    private val launcher = RecordingAndroidToolLauncher()
    private val grants = setOf("location", "location.get")

    @Test
    fun `capture requires both toolbox and Android permission`() = runTest {
        assertThat(response(setOf("location")).reason()).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        fine = false
        coarse = false
        assertThat(response(grants).reason()).isEqualTo(AndroidToolResult.Reason.PERMISSION_REQUIRED)
        verify(exactly = 0) { manager.getCurrentLocation(any(), any(), any(), any<Consumer<Location>>()) }
    }

    @Test
    fun `background read checks Android permission again before sending location`() = runTest {
        val session = AndroidToolSession(toolbox(), StandaloneAndroidToolLauncher) { grants + "location.background" }
        val params = JsonObject(emptyMap())
        assertThat(session.execute("denied", "location.get", params).reason()).isEqualTo(AndroidToolResult.Reason.PERMISSION_REQUIRED)
        verify(exactly = 0) { manager.getCurrentLocation(any(), any(), any(), any<Consumer<Location>>()) }
        background = true
        giveFix()
        val result = session.execute("granted", "location.get", params) as AndroidToolResult.Success
        assertThat(checkNotNull(result.canDisclose).invoke()).isTrue()
        background = false
        assertThat(checkNotNull(result.canDisclose).invoke()).isFalse()
    }

    @Test
    fun `reads a single timestamped location at the permitted precision`() = runTest {
        giveFix()
        val approximate = response(grants) as AndroidToolResult.Success
        assertThat(approximate.payload["lat"]).isEqualTo(JsonPrimitive(48.85))
        assertThat(approximate.payload["isPrecise"]).isEqualTo(JsonPrimitive(false))
        val preciseGrant = grants + "location.precise"
        val precise = response(preciseGrant) as AndroidToolResult.Success
        assertThat(precise.canDisclose).isNotNull()
        assertThat(precise.payload["lat"]).isEqualTo(JsonPrimitive(48.853))
        assertThat(precise.payload["timestamp"]).isEqualTo(JsonPrimitive("2026-01-02T03:04:05Z"))
        assertThat(precise.payload["speedMps"]).isNull()
        fine = false
        val coarseOnly = response(preciseGrant) as AndroidToolResult.Success
        assertThat(coarseOnly.payload["lat"]).isEqualTo(JsonPrimitive(48.85))
        assertThat(coarseOnly.payload["isPrecise"]).isEqualTo(JsonPrimitive(false))
    }

    @Test
    fun `approximate Android permission uses the network provider when fused is unavailable and skips GPS`() = runTest {
        fine = false
        every { manager.hasProvider(LocationManager.FUSED_PROVIDER) } returns false
        every { manager.hasProvider(LocationManager.GPS_PROVIDER) } returns true
        every { manager.isProviderEnabled(LocationManager.GPS_PROVIDER) } returns true
        every { manager.hasProvider(LocationManager.NETWORK_PROVIDER) } returns true
        every { manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } returns true
        giveFix(LocationManager.NETWORK_PROVIDER)
        val approximate = response(grants + "location.precise") as AndroidToolResult.Success
        assertThat(approximate.payload["isPrecise"]).isEqualTo(JsonPrimitive(false))
        verify(exactly = 1) { manager.getCurrentLocation(LocationManager.NETWORK_PROVIDER, any(), any(), any<Consumer<Location>>()) }
        verify(exactly = 0) { manager.getCurrentLocation(LocationManager.GPS_PROVIDER, any(), any(), any<Consumer<Location>>()) }

        every { manager.hasProvider(LocationManager.NETWORK_PROVIDER) } returns false
        assertThat(response(grants).reason()).isEqualTo(AndroidToolResult.Reason.NOT_AVAILABLE)
        verify(exactly = 0) { manager.getCurrentLocation(LocationManager.GPS_PROVIDER, any(), any(), any<Consumer<Location>>()) }
    }

    @Test
    fun `Android permission states and an absent fix have distinct results`() = runTest {
        assertThat(AndroidLocationPermission.read(context)).isEqualTo(AndroidLocationPermission.Precise)
        fine = false
        assertThat(AndroidLocationPermission.read(context)).isEqualTo(AndroidLocationPermission.Approximate)
        every { manager.getCurrentLocation(LocationManager.FUSED_PROVIDER, any(), any(), any<Consumer<Location>>()) } answers {
            lastArg<Consumer<Location?>>().accept(null)
        }
        val noFix = response(grants) as AndroidToolResult.Failure
        assertThat(noFix.reason).isEqualTo(AndroidToolResult.Reason.NOT_AVAILABLE)
        assertThat(noFix.message).contains("location fix")
        every { manager.getCurrentLocation(LocationManager.FUSED_PROVIDER, any(), any(), any<Consumer<Location>>()) } answers {
            coarse = false
            lastArg<Consumer<Location?>>().accept(null)
        }
        assertThat(response(grants).reason()).isEqualTo(AndroidToolResult.Reason.PERMISSION_REQUIRED)
        assertThat(AndroidLocationPermission.read(context)).isEqualTo(AndroidLocationPermission.None)
        assertThat(response(grants).reason()).isEqualTo(AndroidToolResult.Reason.PERMISSION_REQUIRED)
    }

    @Test
    fun `a broad fused fix yields to a more precise permitted GPS fix`() = runTest {
        enableProvider(LocationManager.GPS_PROVIDER)
        giveFix(reportedAccuracy = 2_500f)
        giveFix(LocationManager.GPS_PROVIDER, reportedAccuracy = 9f)

        val result = response(grants + "location.precise") as AndroidToolResult.Success
        assertThat(result.payload["isPrecise"]).isEqualTo(JsonPrimitive(true))
        assertThat(result.payload["accuracyMeters"]).isEqualTo(JsonPrimitive(9.0))
    }

    @Test
    fun `a stalled fused provider leaves time for a network fix without inventing accuracy`() = runTest {
        enableProvider(LocationManager.NETWORK_PROVIDER)
        every { manager.getCurrentLocation(LocationManager.FUSED_PROVIDER, any(), any(), any<Consumer<Location>>()) } answers { }
        giveFix(LocationManager.NETWORK_PROVIDER, reportedAccuracy = null)

        val result = response(grants + "location.precise") as AndroidToolResult.Success
        assertThat(result.payload["isPrecise"]).isEqualTo(JsonPrimitive(false))
        assertThat(result.payload["lat"]).isEqualTo(JsonPrimitive(48.85))
        assertThat(result.payload["accuracyMeters"]).isNull()
    }

    @Test
    fun `maxAge zero rejects a cached fused fix and returns the new GPS measurement`() = runTest {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        enableProvider(LocationManager.GPS_PROVIDER)
        giveFix(reportedAccuracy = 4f, ageMs = 500)
        giveFix(LocationManager.GPS_PROVIDER, reportedAccuracy = 12f)
        val params = buildJsonObject { put("maxAgeMs", 0) }

        val result = response(grants + "location.precise", params) as AndroidToolResult.Success
        assertThat(result.payload["accuracyMeters"]).isEqualTo(JsonPrimitive(12.0))
    }

    @Test
    fun `a grant revoked during the sensor read prevents disclosure`() = runTest {
        var current = grants
        giveFix { current = emptySet() }
        val denied = toolbox().execute("location.get", JsonObject(emptyMap()), launcher) { current }
        assertThat(denied.reason()).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
    }

    @Test
    fun `native invocation retries cannot replay private locations under either ID`() = runTest {
        giveFix()
        val session = AndroidToolSession(toolbox(), launcher) { grants }
        val tools = OpenClawNodeTools("sample-node", session)
        fun request(id: String) = buildJsonObject {
            put("id", id)
            put("nodeId", "sample-node")
            put("command", "location.get")
            put("idempotencyKey", "one-reading")
        }
        val first = checkNotNull(tools.invoke(request("first")))
        assertThat(first["payload"]).isNotNull()
        for (id in listOf("first", "retransmit")) {
            val retry = checkNotNull(tools.invoke(request(id)))
            assertThat(retry["ok"]).isEqualTo(JsonPrimitive(false))
            assertThat(retry["payload"]).isNull()
        }
        verify(exactly = 1) { manager.getCurrentLocation(any(), any(), any(), any<Consumer<Location>>()) }
    }

    private fun enableProvider(provider: String) {
        every { manager.hasProvider(provider) } returns true
        every { manager.isProviderEnabled(provider) } returns true
    }

    private fun giveFix(
        provider: String = LocationManager.FUSED_PROVIDER,
        reportedAccuracy: Float? = 12f,
        ageMs: Long = 0,
        beforeDelivery: () -> Unit = {},
    ) {
        every { manager.getCurrentLocation(provider, any(), any(), any<Consumer<Location>>()) } answers {
            val fix = Location(provider).apply {
                latitude = 48.853
                longitude = 2.296
                reportedAccuracy?.let { accuracy = it }
                speed = 4f
                time = 1_767_323_045_000L
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - (ageMs * 1_000_000L)
            }
            beforeDelivery()
            lastArg<Consumer<Location>>().accept(fix)
        }
    }

    private fun TestScope.toolbox() = DefaultAndroidToolbox(setOf(DeviceLocationToolModule(context)), testCoroutineDispatchers())

    private suspend fun TestScope.response(enabled: Set<String>, params: JsonObject = JsonObject(emptyMap())) =
        toolbox().execute("location.get", params, launcher) { enabled }

    private fun permission(granted: Boolean) = if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED

    private fun AndroidToolResult.reason() = (this as AndroidToolResult.Failure).reason
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.NotificationManager
import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.test.RecordingAndroidToolLauncher
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.tests.testutils.testCoroutineDispatchers
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

class MapsNavigationStatusToolModuleTest : RobolectricTest() {
    private var androidAccess = true
    private val manager = mockk<NotificationManager> {
        every { isNotificationListenerAccessGranted(any()) } answers { androidAccess }
    }
    private val context = mockk<Context> {
        every { getSystemService(NotificationManager::class.java) } returns manager
        every { packageName } returns "example.element"
    }
    private val launcher = RecordingAndroidToolLauncher()
    private val command = AndroidToolCapabilities.MAPS_NAVIGATION_STATUS
    private val noParams = JsonObject(emptyMap())

    @Test
    fun `status is independently authorised and omits unconfirmed fields`() = runTest {
        val status = MapsNavigationStatus(context, backgroundScope)
        val toolbox = DefaultAndroidToolbox(setOf(GoogleMapsToolModule(), MapsNavigationStatusToolModule(status)), testCoroutineDispatchers())
        var current = setOf(AndroidToolCapabilities.MAPS)
        assertThat(toolbox.catalog(launcher, current).map { it.command }).doesNotContain(command)
        val denied = toolbox.execute(command, noParams, launcher) { current } as AndroidToolResult.Failure
        assertThat(denied.reason).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)

        current = setOf(command)
        assertThat(toolbox.catalog(launcher, current).map { it.command }).containsExactly(command)
        val invalid = toolbox.execute(command, JsonObject(mapOf("other" to JsonPrimitive(true))), launcher) { current } as AndroidToolResult.Failure
        assertThat(invalid.reason).isEqualTo(AndroidToolResult.Reason.INVALID_PARAMS)

        status.notifications.replaceActive(listOf(MAPS_PACKAGE), { it }, { "n" }) { MapsNavigationObservation(120L, 30L, "Keep left", "16:15") }
        val local = MapsNavigationHistoryEntry("Keep left", "16:15", -123, 120L, 30L)
        status.history.start(listOf(MAPS_PACKAGE), { it }, { "n" }) { local }
        assertThat(status.navigationHistory.value).containsExactly(local)
        val reading = toolbox.execute(command, noParams, launcher) { current } as AndroidToolResult.Success
        assertThat(reading.payload.keys).containsExactly(
            "status", "source", "navigationActive", "observedAtMs", "notificationPostedAtMs", "instruction", "arrivalTime",
        )
        assertThat(reading.payload["status"]).isEqualTo(JsonPrimitive("observed"))
        assertThat(reading.payload["navigationActive"]).isEqualTo(JsonPrimitive(true))
        assertThat(reading.payload["source"]).isEqualTo(JsonPrimitive("android_notification"))
        assertThat(reading.payload["observedAtMs"]).isEqualTo(JsonPrimitive(120L))
        assertThat(reading.payload["notificationPostedAtMs"]).isEqualTo(JsonPrimitive(30L))
        val canDisclose = checkNotNull(reading.canDisclose)
        assertThat(canDisclose()).isTrue()

        current = setOf(AndroidToolCapabilities.MAPS, command, AndroidToolCapabilities.MAPS_DISABLED)
        assertThat(AndroidToolCapabilities.mapsEnabled(current)).isFalse()
        assertThat(toolbox.catalog(launcher, current)).isEmpty()
        val disabled = toolbox.execute(command, noParams, launcher) { current } as AndroidToolResult.Failure
        assertThat(disabled.reason).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        assertThat(canDisclose()).isFalse()

        current = emptySet()
        assertThat(canDisclose()).isFalse()
        current = setOf(command)
        androidAccess = false
        assertThat(canDisclose()).isFalse()
        assertThat(status.navigationHistory.value).isEmpty()
        val unknown = toolbox.execute(command, noParams, launcher) { current } as AndroidToolResult.Success
        assertThat(unknown.payload).isEqualTo(Json.parseToJsonElement(
            """{"status":"unknown","source":"android_notification","navigationActive":null}""",
        ))

        androidAccess = true
        assertThat(canDisclose()).isFalse()
        assertThat(launcher.submissions).isEmpty()
    }

    @Test
    fun `the existing status returns compact metric progress and removing that Maps notification clears both views`() = runTest {
        val status = MapsNavigationStatus(context, backgroundScope)
        val toolbox = DefaultAndroidToolbox(setOf(MapsNavigationStatusToolModule(status)), testCoroutineDispatchers())
        val progress = MapsNavigationProgress(2, 351, false, listOf(2, 349))
        status.notifications.replaceActive(listOf(MAPS_PACKAGE), { it }, { "route" }) {
            MapsNavigationObservation(120L, 30L, "Keep left", "16:15", progress)
        }
        status.history.start(listOf(MAPS_PACKAGE), { it }, { "route" }) { MapsNavigationHistoryEntry("Keep left", "16:15", null, 120L, 30L, progress) }
        assertThat(status.navigationHistory.value.single().progress).isEqualTo(progress)
        val reading = toolbox.execute(command, noParams, launcher) { setOf(command) } as AndroidToolResult.Success
        assertThat(reading.payload["navigationActive"]).isEqualTo(JsonPrimitive(true))
        val expected = Json.parseToJsonElement(
            """{"progressMeters":2,"maxMeters":351,"indeterminate":false,"segments":[{"lengthMeters":2},{"lengthMeters":349}]}""",
        )
        assertThat(reading.payload["progress"]).isEqualTo(expected)

        status.notifications.removed("example.chat") { error("Foreign key read") }
        status.history.removed("example.chat") { error("Foreign key read") }
        assertThat(checkNotNull(reading.canDisclose).invoke()).isTrue()
        status.notifications.removed(MAPS_PACKAGE) { "route" }
        status.history.removed(MAPS_PACKAGE) { "route" }
        assertThat(checkNotNull(reading.canDisclose).invoke()).isFalse()
        assertThat(status.navigationHistory.value).isEmpty()
        val removed = toolbox.execute(command, noParams, launcher) { setOf(command) } as AndroidToolResult.Success
        assertThat(removed.payload).isEqualTo(Json.parseToJsonElement(
            """{"status":"none","source":"android_notification","navigationActive":false}""",
        ))
    }

    @Test
    fun `an unsuccessful inventory is unknown even while Android permission is granted`() = runTest {
        val status = MapsNavigationStatus(context, backgroundScope)
        val toolbox = DefaultAndroidToolbox(setOf(MapsNavigationStatusToolModule(status)), testCoroutineDispatchers())
        status.notifications.replaceActive<String>(null, { error("No packages") }, { error("No keys") }, { error("No payloads") })
        val result = toolbox.execute(command, noParams, launcher) { setOf(command) } as AndroidToolResult.Success
        assertThat(result.payload["status"]).isEqualTo(JsonPrimitive("unknown"))
        assertThat(result.payload["navigationActive"]).isEqualTo(JsonNull)
    }
}

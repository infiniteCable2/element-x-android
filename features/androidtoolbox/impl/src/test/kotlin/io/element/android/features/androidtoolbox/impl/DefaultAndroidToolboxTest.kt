/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AndroidToolSession
import io.element.android.features.androidtoolbox.test.RecordingAndroidToolLauncher
import io.element.android.tests.testutils.testCoroutineDispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Test

class DefaultAndroidToolboxTest {
    private val launcher = RecordingAndroidToolLauncher()
    private val grants = setOf(AndroidToolCapabilities.MAPS)
    private val query = buildJsonObject { put("query", JsonPrimitive("Sample museum")) }

    @Test
    fun `catalog advertises only granted installed capabilities`() = runTest {
        val toolbox = DefaultAndroidToolbox(setOf(GoogleMapsToolModule()), testCoroutineDispatchers())
        assertThat(toolbox.catalog(launcher, emptySet())).isEmpty()
        assertThat(toolbox.catalog(launcher, grants).map { it.command }).containsExactly("maps.search", "maps.directions", "maps.navigate")
        launcher.availablePackages.clear()
        assertThat(toolbox.catalog(launcher, grants)).isEmpty()
    }

    @Test
    fun `standalone scope reads only opted in headless tools and requires a separate location grant`() = runTest {
        val reads = mutableListOf<String>()
        fun module(capability: String, vararg commands: String) = object : AndroidToolModule {
            override val capability = capability
            override val definitions = commands.map { AndroidToolDefinition(it, "Sample", JsonObject(emptyMap())) }
            override fun isAvailable(launcher: AndroidToolLauncher) = true
            override suspend fun execute(
                command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>,
            ): AndroidToolResult {
                reads.add(command)
                return AndroidToolResult.Success(JsonObject(emptyMap()))
            }
        }
        val status = "device.status"
        val location = "location.get"
        val read = AndroidToolCapabilities.NETWORK_DEVICE_READ_V2
        val stop = AndroidToolCapabilities.NETWORK_DEVICE_STOP
        val modules = setOf(
            module(AndroidToolCapabilities.DEVICE, status),
            module(AndroidToolCapabilities.LOCATION, location),
            module(AndroidToolCapabilities.NETWORK, read, stop),
            GoogleMapsToolModule(),
        )
        var activeGrants = modules.map { it.capability }.toSet() + setOf(status, location, read, stop)
        val toolbox = DefaultAndroidToolbox(modules, testCoroutineDispatchers())
        val background = StandaloneAndroidToolLauncher
        val session = AndroidToolSession(toolbox, background, background.advertisedCommands) { activeGrants }
        val params = JsonObject(emptyMap())
        assertThat(session.catalog().map { it.command }).containsExactly(status, read)
        assertThat(session.execute("status", status, params)).isInstanceOf(AndroidToolResult.Success::class.java)
        assertThat(session.execute("read", read, params)).isInstanceOf(AndroidToolResult.Success::class.java)
        assertThat(session.execute("location", location, params).reason()).isEqualTo(AndroidToolResult.Reason.PERMISSION_REQUIRED)
        activeGrants = activeGrants + AndroidToolCapabilities.LOCATION_BACKGROUND
        assertThat(session.catalog().map { it.command }).containsExactly(status, location, read)
        assertThat(session.execute("location-enabled", location, params)).isInstanceOf(AndroidToolResult.Success::class.java)
        assertThat(session.execute("stop", stop, params).reason()).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        assertThat(session.execute("maps", "maps.search", query).reason()).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        assertThat(background.isInteractive()).isFalse()
        activeGrants = activeGrants - AndroidToolCapabilities.NETWORK
        assertThat(session.execute("revoked", read, params).reason()).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        assertThat(reads).containsExactly(status, read, location).inOrder()
    }

    @Test
    fun `every invocation rechecks grants visibility and installation`() = runTest {
        val toolbox = DefaultAndroidToolbox(setOf(GoogleMapsToolModule()), testCoroutineDispatchers())
        assertThat(toolbox.execute("maps.search", query, launcher) { emptySet() }.reason()).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        launcher.interactive = false
        assertThat(toolbox.execute("maps.search", query, launcher) { grants }.reason()).isEqualTo(AndroidToolResult.Reason.DEVICE_INACTIVE)
        launcher.interactive = true
        launcher.availablePackages.clear()
        assertThat(toolbox.execute("maps.search", query, launcher) { grants }.reason()).isEqualTo(AndroidToolResult.Reason.NOT_AVAILABLE)
        launcher.availablePackages.add("com.google.android.apps.maps")
        assertThat(toolbox.execute("unregistered", query, launcher) { grants }.reason()).isEqualTo(AndroidToolResult.Reason.UNKNOWN_COMMAND)
        assertThat(launcher.submissions).isEmpty()
        assertThat(toolbox.execute("maps.search", query, launcher) { grants }).isInstanceOf(AndroidToolResult.Success::class.java)
        assertThat(launcher.submissions).hasSize(1)
    }

    @Test
    fun `profile background permission applies to the command rather than the whole catalog`() = runTest {
        val device = AndroidToolCapabilities.DEVICE
        val status = object : AndroidToolModule {
            override val capability = device
            override val definitions = listOf(AndroidToolDefinition("device.status", "Sample", JsonObject(emptyMap()), requiresForeground = false))
            override fun isAvailable(launcher: AndroidToolLauncher) = true
            override suspend fun execute(
                command: String,
                params: JsonObject,
                launcher: AndroidToolLauncher,
                grants: suspend () -> Set<String>,
            ) = AndroidToolResult.Success(params) { device in grants() }
        }
        launcher.interactive = false
        val profile = object : AndroidToolLauncher by launcher {
            override val permitsBackgroundActions = true
        }
        var consent = grants + setOf(device, "device.status")
        val toolbox = DefaultAndroidToolbox(setOf(status, GoogleMapsToolModule()), testCoroutineDispatchers())
        val result = toolbox.execute("device.status", JsonObject(emptyMap()), profile) { consent } as AndroidToolResult.Success
        assertThat(checkNotNull(result.canDisclose).invoke()).isTrue()
        val blocked = toolbox.execute("maps.search", query, profile) { consent } as AndroidToolResult.Failure
        assertThat(blocked.reason).isEqualTo(AndroidToolResult.Reason.DEVICE_INACTIVE)
        assertThat(blocked.message).contains("Open Element")
        assertThat(launcher.submissions).isEmpty()
        consent -= device
        assertThat(checkNotNull(result.canDisclose).invoke()).isFalse()
    }

    @Test(expected = IllegalStateException::class)
    fun `conflicting modules fail instead of silently changing the handler`() = runTest {
        DefaultAndroidToolbox(setOf(GoogleMapsToolModule(), GoogleMapsToolModule()), testCoroutineDispatchers())
    }

    @Test
    fun `revocation while dispatch is queued is checked on the launch dispatcher`() = runTest {
        var current = grants
        val toolbox = DefaultAndroidToolbox(setOf(GoogleMapsToolModule()), testCoroutineDispatchers())
        val pending = async(start = CoroutineStart.UNDISPATCHED) { toolbox.execute("maps.search", query, launcher) { current } }
        current = emptySet()
        assertThat(pending.await().reason()).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        assertThat(launcher.submissions).isEmpty()
    }

    private fun AndroidToolResult.reason() = (this as AndroidToolResult.Failure).reason
}

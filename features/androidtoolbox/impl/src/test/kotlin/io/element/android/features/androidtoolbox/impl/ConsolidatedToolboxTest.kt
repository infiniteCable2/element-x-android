/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.provider.AlarmClock
import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities as Capabilities
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AndroidToolSession
import io.element.android.features.androidtoolbox.api.MatrixNodeCarrier
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthEntry
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentity
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentityStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceProof
import io.element.android.features.androidtoolbox.api.OpenClawNodeConnection
import io.element.android.features.androidtoolbox.api.OpenClawNodeTools
import io.element.android.features.androidtoolbox.test.RecordingAndroidToolLauncher
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantToolApp
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.tests.testutils.testCoroutineDispatchers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test

class ConsolidatedToolboxTest : RobolectricTest() {
    private val clockApp = AssistantToolApp("clock-one", "example.clock.one", setOf("clock.alarm.set", "clock.timer.set"))
    private val otherClock = AssistantToolApp("clock-two", "example.clock.two", setOf("clock.alarm.set"))
    private val selectedChat = AssistantChat(SessionId("@sample:example.org"), RoomId("!assistant:example.org"), voiceEnabled = true)
    private val selected = MutableStateFlow<AssistantChat?>(selectedChat)
    private val context = mockk<Context>()
    private val preferences = mockk<AppPreferencesStore> { every { getAssistantChatFlow() } returns selected }
    private val targets = AndroidToolTargets(context, preferences)
    private val launches = mutableListOf<Pair<Intent, String?>>()
    private val launcher = object : AndroidToolLauncher by RecordingAndroidToolLauncher() {
        override fun submitIntent(intent: Intent, selectedPackage: String?): AndroidToolResult {
            launches.add(intent to selectedPackage)
            return AndroidToolResult.Success(buildJsonObject { put("status", "submitted") })
        }
    }

    @Test
    fun `aliases and per app permissions permit two targets without falling back to an unapproved package`() = runTest {
        val category = Capabilities.CLOCK
        val command = "clock.alarm.set"
        val grants = setOf(category, command, "clock.timer.set")
        val choice = selectedChat.copy(toolApps = mapOf(category to listOf(clockApp, otherClock)))
        selected.value = choice
        val toolbox = DefaultAndroidToolbox(setOf(ClockIntentToolModule(targets)), testCoroutineDispatchers())
        val alarm = objectFrom("""{"hour":7,"minute":30}""")
        assertThat(toolbox.execute(command, alarm, launcher) { grants }.reason()).isEqualTo(AndroidToolResult.Reason.TARGET_REQUIRED)
        assertThat(toolbox.execute(command, alarm + ("packageName" to JsonPrimitive(otherClock.packageName)), launcher) { grants }.reason())
            .isEqualTo(AndroidToolResult.Reason.INVALID_PARAMS)
        assertThat(toolbox.execute(command, alarm + ("app" to JsonPrimitive("unknown")), launcher) { grants }.reason())
            .isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        selected.value = choice.copy(toolDefaultAppAliases = mapOf(category to clockApp.alias))
        toolbox.execute(command, alarm, launcher) { grants }
        toolbox.execute(command, alarm + ("app" to JsonPrimitive(otherClock.alias)), launcher) { grants }
        assertThat(launches.map { it.second }).containsExactly(clockApp.packageName, otherClock.packageName).inOrder()
        assertThat(launches.first().first.action).isEqualTo(AlarmClock.ACTION_SET_ALARM)
        assertThat(launches.first().first.getIntExtra(AlarmClock.EXTRA_HOUR, -1)).isEqualTo(7)
        assertThat(toolbox.execute("clock.timer.set", objectFrom("""{"seconds":120,"app":"clock-two"}"""), launcher) { grants }.reason())
            .isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        assertThat(launches).hasSize(2)
    }

    @Test
    fun `dial and drafts use bounded Android intents with no direct delivery`() = runTest {
        val categories = mapOf(Capabilities.PHONE to "phone.dial", Capabilities.SMS to "messages.sms.draft", Capabilities.EMAIL to "messages.email.draft",
            Capabilities.CALENDAR to "calendar.event.draft")
        val grants = categories.keys + categories.values
        selected.value = selectedChat.copy(toolApps = categories.mapValues { (category, command) ->
            listOf(AssistantToolApp("test-$category", "example.$category.target", setOf(command)))
        })
        val modules = setOf(PhoneIntentToolModule(targets), SmsIntentToolModule(targets), EmailIntentToolModule(targets), CalendarIntentToolModule(targets))
        val toolbox = DefaultAndroidToolbox(modules, testCoroutineDispatchers())
        toolbox.execute("phone.dial", objectFrom("""{"number":"+1 (555) 0100"}"""), launcher) { grants }
        toolbox.execute("messages.sms.draft", objectFrom("""{"to":"5550100","body":"sample"}"""), launcher) { grants }
        toolbox.execute("messages.email.draft", objectFrom("""{"to":"sample@example.org","body":"x&bcc=b@example.org"}"""), launcher) { grants }
        toolbox.execute("calendar.event.draft", objectFrom("""{"title":"Sample","startMs":60000,"durationMinutes":30}"""), launcher) { grants }
        assertThat(launches.map { it.first.action }).containsExactly(Intent.ACTION_DIAL, Intent.ACTION_SENDTO, Intent.ACTION_SENDTO, Intent.ACTION_INSERT)
            .inOrder()
        assertThat(launches[0].first.data?.schemeSpecificPart).isEqualTo("+15550100")
        assertThat(launches[2].first.data.toString()).contains("%26bcc%3D")
    }

    @Test
    fun `calendar permissions and selected IDs remain required until delivery`() = runTest {
        var permitted = true
        val data = mockk<ToolboxCalendars> {
            every { hasAccess() } answers { permitted }
            coEvery { events(setOf(10L), 10_000L, 20_000L, 20) } returns listOf(objectFrom("""{"title":"Sample"}"""))
        }
        selected.value = selectedChat.copy(toolCalendarIds = setOf(10L))
        val command = "calendar.events.list"
        val grants = setOf(Capabilities.CALENDAR, command)
        val toolbox = DefaultAndroidToolbox(setOf(CalendarReadToolModule(data, targets)), testCoroutineDispatchers())
        val params = objectFrom("""{"startMs":10000,"endMs":20000}""")
        val reading = toolbox.execute(command, params, launcher) { grants } as AndroidToolResult.Success
        val canDisclose = checkNotNull(reading.canDisclose)
        assertThat(canDisclose()).isTrue()
        selected.value = selectedChat
        assertThat(canDisclose()).isFalse()
        permitted = false
        assertThat(toolbox.execute(command, params, launcher) { grants }.reason()).isEqualTo(AndroidToolResult.Reason.PERMISSION_REQUIRED)
    }

    @Test
    fun `media honors approved active app and never reads Spotify track metadata`() = runTest {
        var permission = true
        val controller = mockk<MediaController> {
            every { playbackState } returns mockk<PlaybackState> { every { state } returns PlaybackState.STATE_PLAYING }
        }
        val media = mockk<ToolboxMediaSessions> {
            every { hasAccess() } answers { permission }
            every { activePackages() } returns setOf("com.spotify.music")
            every { session("com.spotify.music") } returns controller
        }
        val command = "media.playback.status"
        val grants = setOf(Capabilities.MEDIA, command)
        selected.value = selectedChat.copy(toolApps = mapOf(Capabilities.MEDIA to listOf(AssistantToolApp("spotify", "com.spotify.music", setOf(command)))))
        val toolbox = DefaultAndroidToolbox(setOf(MediaPlaybackToolModule(media, targets)), testCoroutineDispatchers())
        val result = toolbox.execute(command, objectFrom("""{"app":"spotify"}"""), launcher) { grants } as AndroidToolResult.Success
        assertThat(result.payload["state"]).isEqualTo(JsonPrimitive("playing"))
        verify(exactly = 0) { controller.metadata }
        permission = false
        assertThat(checkNotNull(result.canDisclose).invoke()).isFalse()
    }

    @Test
    fun `Spotify item links are scoped to the opted in native package`() = runTest {
        val command = "media.item.open"
        val grants = setOf(Capabilities.MEDIA, command)
        val spotify = AssistantToolApp("spotify", SPOTIFY_PACKAGE, setOf(command))
        selected.value = selectedChat.copy(toolApps = mapOf(Capabilities.MEDIA to listOf(spotify)))
        val toolbox = DefaultAndroidToolbox(setOf(SpotifyItemToolModule(targets)), testCoroutineDispatchers())
        val installed = object : AndroidToolLauncher by launcher {
            override fun isAppAvailable(packageName: String) = packageName == SPOTIFY_PACKAGE
        }
        val id = "AbC123Def456Ghi789Jkl0"
        val params = objectFrom("""{"uri":"https://open.spotify.com/playlist/$id?si=ab12","app":"spotify"}""")
        val submitted = toolbox.execute(command, params, installed) { grants } as AndroidToolResult.Success
        assertThat(submitted.payload["status"]).isEqualTo(JsonPrimitive("submitted"))
        assertThat(launches.single().second).isEqualTo(SPOTIFY_PACKAGE)
        assertThat(launches.single().first.data.toString()).isEqualTo("spotify:playlist:$id")
        val wrongHost = params + ("uri" to JsonPrimitive("https://open.spotify.com.example.org/playlist/$id"))
        assertThat(toolbox.execute(command, wrongHost, installed) { grants }.reason()).isEqualTo(AndroidToolResult.Reason.INVALID_PARAMS)
        val disabled = spotify.copy(enabled = false)
        selected.value = selectedChat.copy(toolApps = mapOf(Capabilities.MEDIA to listOf(disabled)))
        assertThat(toolbox.execute(command, params, installed) { grants }.reason()).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        assertThat(launches).hasSize(1)
    }

    @Test
    fun `all 33 toolbox commands fit the native Matrix connect and catalog update with headroom`() = runTest {
        every { context.getSystemService(LocationManager::class.java) } returns mockk()
        val chargerNetwork = mockk<GoEChargerNetwork> { every { availabilityFailure() } returns null }
        val modules = setOf(
            GoogleMapsToolModule(), MapsNavigationStatusToolModule(mockk()), DeviceLocationToolModule(context), ClockIntentToolModule(targets),
            CalendarIntentToolModule(targets), CalendarReadToolModule(mockk(), targets), SmsIntentToolModule(targets), EmailIntentToolModule(targets),
            PhoneIntentToolModule(targets), MediaPlaybackToolModule(mockk(), targets), SpotifyItemToolModule(targets),
            DeviceStatusToolModule(context), DeviceSensorToolModule(mockk()), AppNotificationToolModule(mockk(), targets),
            GoEChargerToolModule(chargerNetwork, preferences),
        )
        val definitions = modules.flatMap { it.definitions }
        val grants = modules.map { it.capability }.toSet() + definitions.filterNot { it.enabledWithLegacyGroup }.map { it.command }
        val toolbox = DefaultAndroidToolbox(modules, testCoroutineDispatchers())
        val apkApps = object : AndroidToolLauncher by launcher {
            override fun isAppAvailable(packageName: String) = true
        }
        val roomId = "!${"r".repeat(43)}:matrix.berlin.de.regional-federation-bridge-for-private-android-toolbox.example.org"
        assertThat(roomId.toByteArray(Charsets.UTF_8).size).isEqualTo(128)
        val carrier = MatrixNodeCarrier(roomId, { 0L })
        carrier.open()
        val requests = mutableListOf<JsonObject>()
        val identity = OpenClawDeviceIdentity("a".repeat(64), "p".repeat(43))
        val token = "t".repeat(64)
        val identities = mockk<OpenClawDeviceIdentityStore> {
            coEvery { loadOrCreate() } returns Result.success(identity)
            coEvery { signV3(any()) } answers {
                val claim = firstArg<OpenClawDeviceAuthClaim>()
                Result.success(OpenClawDeviceProof(identity.deviceId, identity.publicKey, "s".repeat(86), claim.signedAtMs, claim.nonce))
            }
        }
        val credentials = mockk<OpenClawDeviceAuthStore> {
            coEvery { loadEntry(any()) } returns Result.success(OpenClawDeviceAuthEntry(token, "node", emptyList(), 1))
            coEvery { saveToken(any(), token, emptyList(), token) } returns Result.success(true)
        }
        val connection = OpenClawNodeConnection(
            "sample-gateway",
            "26.11.0.20",
            identities,
            credentials,
            tools = { OpenClawNodeTools(it, AndroidToolSession(toolbox, apkApps) { grants }) },
            setup = null,
            isCurrent = { true },
            send = { request ->
                val bytes = carrier.frame(request).toByteArray(Charsets.UTF_8).size
                println("${request.getValue("method").jsonPrimitive.content} Matrix envelope (128-byte room ID): $bytes bytes")
                assertThat(bytes).isAtMost(MatrixNodeCarrier.MAX_BYTES - 128)
                requests.add(request)
            },
            elapsedRealtimeMs = { 0L },
            onPaired = { error("The test uses an already paired node.") },
        )
        connection.receive(objectFrom(
            """{"type":"event","event":"connect.challenge","payload":{"nonce":"00000000-0000-4000-8000-000000000001","ts":1796000000000}}"""
        ))
        val connect = requests.single()
        assertThat(connect["method"]).isEqualTo(JsonPrimitive("connect"))
        val connectParams = connect.getValue("params").jsonObject
        assertThat(connectParams.keys).containsExactly("minProtocol", "maxProtocol", "client", "role", "scopes", "commands", "auth", "device")
        assertThat(connectParams.getValue("commands").jsonArray.map { it.jsonPrimitive.content })
            .containsExactlyElementsIn(definitions.map { it.command })
        suspend fun acknowledge(request: JsonObject, payload: JsonObject) = connection.receive(buildJsonObject {
            put("type", "res")
            put("id", request.getValue("id"))
            put("ok", true)
            put("payload", payload)
        })
        acknowledge(connect, objectFrom("""{"type":"hello-ok","protocol":4,"auth":{"role":"node","scopes":[],"deviceToken":"$token"}}"""))
        val update = requests.last()
        assertThat(update["method"]).isEqualTo(JsonPrimitive("node.pluginTools.update"))
        val updateParams = update.getValue("params").jsonObject
        assertThat(updateParams.keys).containsExactly("tools")
        val tools = updateParams.getValue("tools").jsonArray
        assertThat(tools).hasSize(33)
        val schemas = tools.map { it.jsonObject }.associate { it.getValue("command").jsonPrimitive.content to it.getValue("parameters") }
        assertThat(schemas).containsExactlyEntriesIn(definitions.associate { it.command to it.parameters })
        acknowledge(update, objectFrom("{}"))
        assertThat(connection.phase.value).isEqualTo(OpenClawNodeConnection.Phase.Ready)
    }

    private fun objectFrom(json: String) = Json.parseToJsonElement(json) as JsonObject
    private operator fun JsonObject.plus(field: Pair<String, JsonPrimitive>) = JsonObject(toMap() + field)
    private fun AndroidToolResult.reason() = (this as AndroidToolResult.Failure).reason
}

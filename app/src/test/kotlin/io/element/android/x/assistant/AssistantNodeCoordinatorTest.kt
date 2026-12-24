/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.appnav.session.ToolboxSyncRequest
import io.element.android.features.androidtoolbox.api.AndroidAppLaunch
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolLauncherFactory
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AssistantNodePairing
import io.element.android.features.androidtoolbox.api.MatrixNodeCarrier
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthClaim
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthEntry
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentity
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentityStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceProof
import io.element.android.features.androidtoolbox.api.OpenClawDeviceTokenSlot
import io.element.android.features.androidtoolbox.api.OpenClawNodeBinding
import io.element.android.features.androidtoolbox.api.OpenClawNodeBindingStore
import io.element.android.features.androidtoolbox.impl.DefaultAndroidToolbox
import io.element.android.features.androidtoolbox.impl.GoogleMapsToolModule
import io.element.android.features.networkmonitor.api.NetworkMonitor
import io.element.android.features.networkmonitor.api.NetworkStatus
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannel
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannelFactory
import io.element.android.libraries.matrix.api.device.EncryptedDeviceMessage
import io.element.android.libraries.matrix.api.device.MatrixDevicePeer
import io.element.android.libraries.matrix.api.room.BaseRoom
import io.element.android.libraries.matrix.api.room.CurrentUserMembership
import io.element.android.libraries.matrix.api.sync.SyncService
import io.element.android.libraries.matrix.api.sync.SyncState
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantWifiGrant
import io.element.android.tests.testutils.testCoroutineDispatchers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.io.IOException
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantNodeCoordinatorTest {
    @Test
    fun `settings pairing stores the binding on the strict targeted channel without publishing a catalog`() = runTest {
        val fixture = Fixture(this).apply { nodeEnabled = false }
        assertThat(fixture.status().pairing).isEqualTo(AssistantToolboxStatus.Pairing.Missing)
        val result = async { fixture.pair() }
        assertThat(result.await()).isEqualTo(AssistantNodePairing.Outcome.Paired)
        assertThat(fixture.gateway.catalogPublished.isCompleted).isFalse()
        assertThat(fixture.bindingSaved).isTrue()
        assertThat(fixture.actions).isEmpty()
        assertThat(fixture.gateway.closed).isTrue()
        assertThat(fixture.gateway.connectAuth!!.keys).containsExactly("bootstrapToken")
        assertThat(fixture.gateway.peer!!.requireVerified).isTrue()
        assertThat(fixture.gateway.peer!!.userId.value).isEqualTo(fixture.binding.peerUserId)
        assertThat(fixture.gateway.peer!!.deviceId.value).isEqualTo(fixture.binding.peerDeviceId)
        assertThat(fixture.status()).isEqualTo(AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved))
        assertThat(fixture.coordinator.observeStatus(fixture.chat.copy(roomId = RoomId("!other:example.org"))).first().pairing)
            .isEqualTo(AssistantToolboxStatus.Pairing.Missing)
    }

    @Test
    fun `Node off blocks both links even with a saved pairing and approved Toolbox actions`() = runTest {
        val fixture = Fixture(this).apply {
            nodeEnabled = false
            bindingSaved = true
            deviceToken = "saved-device-token"
        }
        fixture.coordinator.runStandalone(fixture.binding)
        fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true }

        assertThat(fixture.gateway.opened.isCompleted).isFalse()
        assertThat(fixture.syncStarts).isEqualTo(0)
        assertThat(fixture.status().pairing).isEqualTo(AssistantToolboxStatus.Pairing.Saved)
    }

    @Test
    fun `a room we have left must not open the node link`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        fixture.membership = CurrentUserMembership.LEFT
        fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true }
        assertThat(fixture.gateway.opened.isCompleted).isFalse()
    }

    @Test
    fun `gateway rejection keeps pairing saved and a successful redial restores the live link`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        fixture.gateway.rejectConnect = true
        fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true }
        assertThat(fixture.status()).isEqualTo(
            AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved, lastFailure = AssistantToolboxStatus.Failure.Rejected)
        )
        assertThat(fixture.deviceToken).isEqualTo("saved-device-token")

        val next = fixture.nextGateway()
        next.answerOpen = false
        val retry = launch { fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true } }
        next.opened.await()
        assertThat(fixture.status().connection).isEqualTo(AssistantToolboxStatus.Connection.Connecting)
        next.challenge()
        next.catalogPublished.await()
        runCurrent()
        assertThat(fixture.status()).isEqualTo(
            AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved, AssistantToolboxStatus.Connection.Connected)
        )
        retry.cancelAndJoin()
        assertThat(fixture.status()).isEqualTo(AssistantToolboxStatus(AssistantToolboxStatus.Pairing.Saved))
    }

    @Test
    fun `ready call reconnect traverses carrier native catalog Maps and native result then revokes on call end`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        val running = backgroundScope.launch {
            fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> fixture.current }
        }
        withTimeout(5_000) { fixture.gateway.catalogPublished.await() }
        runCurrent()
        fixture.gateway.invocation()
        val result = withTimeout(5_000) { fixture.gateway.result.await() }
        assertThat(result["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(result["payload"]!!.jsonObject["status"]).isEqualTo(JsonPrimitive("submitted"))
        assertThat(fixture.actions.single().packageName).isEqualTo("com.google.android.apps.maps")
        assertThat(fixture.actions.single().uri).contains("Sample%20museum")
        assertThat(fixture.gateway.connectAuth!!.keys).containsExactly("deviceToken")
        fixture.current = false
        fixture.gateway.invocation(id = "after-call")
        withTimeout(5_000) { running.join() }
        assertThat(fixture.actions).hasSize(1)
        assertThat(fixture.gateway.closed).isTrue()
    }

    @Test
    fun `quick redial waits for the previous Node close and then publishes tools`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        val previous = fixture.gateway
        previous.blockClose = true
        val first = launch { fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true } }
        previous.catalogPublished.await()
        first.cancel()
        previous.closeRequested.await()

        val next = fixture.nextGateway()
        val second = launch { fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true } }
        try {
            runCurrent()
            assertThat(second.isActive).isTrue()
            assertThat(next.opened.isCompleted).isFalse()
            previous.allowClose.complete(Unit)
            first.join()
            next.catalogPublished.await()
            next.invocation()
            assertThat(next.result.await()["ok"]).isEqualTo(JsonPrimitive(true))
        } finally {
            previous.allowClose.complete(Unit)
            second.cancelAndJoin()
        }
    }

    @Test
    fun `native hello cannot escalate role and sequence gap cannot save pairing`() = runTest {
        for (invalidRole in listOf(true, false)) {
            val fixture = Fixture(this)
            fixture.gateway.operatorHello = invalidRole
            fixture.gateway.skipSequence = !invalidRole
            assertThat(fixture.pair()).isEqualTo(AssistantNodePairing.Outcome.Failed)
            assertThat(fixture.bindingSaved).isFalse()
            assertThat(fixture.actions).isEmpty()
        }
    }

    @Test
    fun `dismissal while waiting for challenge closes subscription and does not send bootstrap`() = runTest {
        val fixture = Fixture(this)
        fixture.gateway.answerOpen = false
        val pairing = launch { fixture.pair() }
        fixture.gateway.opened.await()
        pairing.cancelAndJoin()
        assertThat(fixture.gateway.connectAuth).isNull()
        assertThat(fixture.gateway.detached.isCompleted).isTrue()
        assertThat(fixture.gateway.closed).isTrue()
        assertThat(fixture.bindingSaved).isFalse()
    }

    @Test
    fun `missing or malformed original deadline closes the carrier without dispatching Maps`() = runTest {
        for (expires in listOf(null, Long.MAX_VALUE)) {
            val fixture = Fixture(this)
            fixture.bindingSaved = true
            fixture.deviceToken = "saved-device-token"
            fixture.gateway.expiresAtMs = expires
            val running = launch {
                fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> fixture.current }
            }
            fixture.gateway.catalogPublished.await()
            runCurrent()
            fixture.gateway.invocation()
            withTimeout(5_000) { running.join() }
            assertThat(fixture.actions).isEmpty()
            assertThat(fixture.gateway.closed).isTrue()
        }
    }

    @Test
    fun `expired invocation is rejected without closing the authenticated toolbox link`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        fixture.gateway.expiresAtMs = 1234
        val running = launch { fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true } }
        fixture.gateway.catalogPublished.await()
        fixture.gateway.invocation()
        assertThat(withTimeout(5_000) { fixture.gateway.result.await() }["ok"]).isEqualTo(JsonPrimitive(false))
        assertThat(fixture.actions).isEmpty()
        assertThat(fixture.status().connection).isEqualTo(AssistantToolboxStatus.Connection.Connected)
        running.cancelAndJoin()
    }

    @Test
    fun `deadline expiring during awaited grant resolution is checked again at actual Maps dispatch`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        val running = backgroundScope.launch {
            fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> fixture.current }
        }
        fixture.gateway.catalogPublished.await()
        runCurrent()
        fixture.selectionReadsBeforeExpiry = 1
        fixture.gateway.invocation()
        assertThat(fixture.gateway.result.await()["ok"]).isEqualTo(JsonPrimitive(false))
        assertThat(fixture.actions).isEmpty()
        running.cancelAndJoin()
    }

    @Test
    fun `hidden surface and revoked Maps grant prevent side effects on authenticated link`() = runTest {
        for (hide in listOf(true, false)) {
            val fixture = Fixture(this)
            fixture.bindingSaved = true
            fixture.deviceToken = "saved-device-token"
            val running = backgroundScope.launch {
                fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> fixture.current }
            }
            fixture.gateway.catalogPublished.await()
            runCurrent()
            if (hide) fixture.visible = false else fixture.mapsEnabled = false
            fixture.gateway.invocation()
            assertThat(fixture.gateway.result.await()["ok"]).isEqualTo(JsonPrimitive(false))
            assertThat(fixture.actions).isEmpty()
            running.cancelAndJoin()
        }
    }

    @Test
    fun `location uses the visible assistant and requires separate consent on the lock screen`() = runTest {
        for (display in LocationDisplay.entries) {
            val fixture = Fixture(this)
            fixture.bindingSaved = true
            fixture.deviceToken = "saved-device-token"
            fixture.locationEnabled = true
            fixture.visible = display == LocationDisplay.Element || display == LocationDisplay.OtherApp
            if (display == LocationDisplay.OtherApp) fixture.showReplacementSurface()
            val running = backgroundScope.launch {
                fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true }
            }
            withTimeout(5_000) { fixture.gateway.catalogPublished.await() }
            val announced = checkNotNull(fixture.gateway.announcedCommands).contains(JsonPrimitive("location.get"))
            assertThat(announced).isEqualTo(fixture.visible)
            fixture.gateway.invocation(command = "location.get", params = "{}")
            val response = withTimeout(5_000) { fixture.gateway.result.await() }
            val expectedError = when (display) {
                LocationDisplay.Hidden -> "PERMISSION_REQUIRED"
                LocationDisplay.LockScreen -> "PERMISSION_REQUIRED"
                LocationDisplay.Element, LocationDisplay.OtherApp -> null
            }
            assertThat(response["ok"]).isEqualTo(JsonPrimitive(expectedError == null))
            assertThat(response["error"]?.jsonObject?.get("code")).isEqualTo(expectedError?.let { JsonPrimitive(it) })
            assertThat(fixture.locationReads).isEqualTo(if (expectedError == null) 1 else 0)
            running.cancelAndJoin()
        }
    }

    @Test
    fun `lock screen catalog includes opted-in location even with no visible assistant surface`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        fixture.locationEnabled = true
        fixture.backgroundLocationEnabled = true
        fixture.visible = false
        val running = backgroundScope.launch {
            fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true }
        }
        withTimeout(5_000) { fixture.gateway.catalogPublished.await() }
        assertThat(checkNotNull(fixture.gateway.announcedCommands)).contains(JsonPrimitive("location.get"))
        fixture.gateway.invocation(command = "location.get", params = "{}")
        val response = withTimeout(5_000) { fixture.gateway.result.await() }
        assertThat(response["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(fixture.locationReads).isEqualTo(1)
        running.cancelAndJoin()
    }

    @Test
    fun `legacy gateway keeps the read link and does not open foreground tools`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        fixture.deviceStatusEnabled = true
        val running = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(5_000) { fixture.gateway.catalogPublished.await() }
        runCurrent()
        assertThat(fixture.gateway.announcedCommands).containsExactly(JsonPrimitive("device.status"))
        assertThat(fixture.gateway.openCount).isEqualTo(1)
        assertThat(fixture.syncStarts).isEqualTo(1)
        var reportedReadOnly = false
        withTimeout(500) {
            fixture.coordinator.runAssistant(
                fixture.binding.sessionId, fixture.binding.roomId, onReadOnlyLink = { reportedReadOnly = true },
            ) { _, _ -> true }
        }
        assertThat(reportedReadOnly).isTrue()
        assertThat(fixture.gateway.openCount).isEqualTo(1)
        fixture.gateway.invocation(command = "device.status", params = "{}")
        assertThat(withTimeout(5_000) { fixture.gateway.result.await() }["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isTrue()
        running.cancelAndJoin()
        assertThat(fixture.gateway.closed).isTrue()
        assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isFalse()
    }

    @Test
    fun `profile link works without a call and a separate visible voice room can share the exact verified peer`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
            visible = false
            chargerConfigured = true
        }
        val discovery = fixture.gateway.apply {
            answerOpen = false
            foregroundScopeProof = JsonPrimitive(true)
            supportsProfileActions = true
        }
        val running = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(5_000) { discovery.opened.await() }
        val profile = fixture.nextGateway().apply {
            requireRetirementOf = discovery
            profileActionsProof = JsonPrimitive(true)
        }
        discovery.challenge()
        withTimeout(5_000) { profile.catalogPublished.await() }
        assertThat(discovery.connectAuth).isNull()
        assertThat(profile.profileActionsRequested).isTrue()
        assertThat(profile.announcedCommands).containsAtLeast(JsonPrimitive("device.status"), JsonPrimitive("maps.search"))
        val chargerRead = JsonPrimitive(AndroidToolCapabilities.NETWORK_DEVICE_READ_V2)
        assertThat(profile.announcedCommands).contains(chargerRead)
        assertThat(profile.catalogCommands).doesNotContain(chargerRead)
        assertThat(profile.invokeTool("charger-on-mobile", AndroidToolCapabilities.NETWORK_DEVICE_READ_V2, "{}")["error"]?.jsonObject?.get("code"))
            .isEqualTo(JsonPrimitive("NODE_NOT_READY"))
        assertThat(profile.readStatus("background-status")["ok"]).isEqualTo(JsonPrimitive(true))
        val blocked = profile.invokeTool("no-visible-surface", "maps.search", """{"query":"Sample museum"}""")
        assertThat(blocked.getValue("error").jsonObject["code"]).isEqualTo(JsonPrimitive("DEVICE_INACTIVE"))
        assertThat(fixture.actions).isEmpty()

        fixture.allowHandoffNotification = true
        val confirmation = async { profile.invokeTool("user-handoff", "maps.search", """{"query":"Sample museum"}""") }
        fixture.approveHandoff()
        assertThat(confirmation.await()["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(fixture.actions).hasSize(1)
        fixture.allowHandoffNotification = false
        fixture.setElementWindowVisible(true)
        assertThat(profile.invokeTool("foreground-app", "maps.search", """{"query":"Sample museum"}""")["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(fixture.actions).hasSize(2)
        fixture.setElementWindowVisible(false)
        fixture.mapsEnabled = false
        val revoked = profile.invokeTool("revoked-grant", "maps.search", """{"query":"Sample museum"}""")
        assertThat(revoked.getValue("error").jsonObject["code"]).isEqualTo(JsonPrimitive("NOT_AUTHORIZED"))
        fixture.mapsEnabled = true
        fixture.visible = true
        val voiceRoom = "!voice:example.org"
        var rejected = false
        withTimeout(500) {
            fixture.coordinator.runAssistant(fixture.binding.sessionId, voiceRoom, onReadOnlyLink = { rejected = true }) { _, _ -> false }
        }
        assertThat(rejected).isTrue()
        assertThat(profile.invokeTool("unmatched-peer", "maps.search", """{"query":"Sample museum"}""")
            .getValue("error").jsonObject["code"]).isEqualTo(JsonPrimitive("DEVICE_INACTIVE"))
        val call = backgroundScope.launch {
            fixture.coordinator.runAssistant(fixture.binding.sessionId, voiceRoom) { userId, deviceId ->
                userId == fixture.binding.peerUserId && deviceId == fixture.binding.peerDeviceId
            }
        }
        runCurrent()
        assertThat(profile.invokeTool("visible-call", "maps.search", """{"query":"Sample museum"}""")["ok"]).isEqualTo(JsonPrimitive(true))
        call.cancelAndJoin()
        assertThat(profile.readStatus("after-call")["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(profile.invokeTool("old-voice-window", "maps.search", """{"query":"Sample museum"}""")
            .getValue("error").jsonObject["code"]).isEqualTo(JsonPrimitive("DEVICE_INACTIVE"))
        assertThat(profile.openCount).isEqualTo(1)
        assertThat(fixture.actions).hasSize(3)
        running.cancelAndJoin()
    }

    @Test
    fun `requested profile authority requires confirmation from the pinned gateway`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
        }
        val discovery = fixture.gateway.apply {
            answerOpen = false
            foregroundScopeProof = JsonPrimitive(true)
            supportsProfileActions = true
        }
        val running = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(5_000) { discovery.opened.await() }
        val profile = fixture.nextGateway().apply { profileActionsProof = JsonPrimitive("true") }
        discovery.challenge()
        withTimeout(5_000) { running.join() }
        assertThat(profile.profileActionsRequested).isTrue()
        assertThat(profile.connectAuth).isNull()
        assertThat(profile.catalogPublished.isCompleted).isFalse()
    }

    @Test
    fun `independent link ends when the saved peer can no longer be verified`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        val running = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(5_000) { fixture.gateway.catalogPublished.await() }
        fixture.current = false
        withTimeout(5_000) { running.join() }
        assertThat(fixture.gateway.closed).isTrue()
        assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isFalse()
    }

    @Test
    fun `sync may recover in place and a detached reader reopens with the same pinned node`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
            deviceStatusEnabled = true
        }
        val original = fixture.gateway
        val reading = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(5_000) { original.catalogPublished.await() }
        val replacement = fixture.nextGateway().apply { requireRetirementOf = original }
        fixture.syncState.value = SyncState.Offline
        advanceTimeBy(3_000)
        fixture.syncState.value = SyncState.Running
        runCurrent()
        assertThat(replacement.opened.isCompleted).isFalse()
        assertThat(original.isActive).isTrue()

        original.disconnect()
        withTimeout(500) { original.detached.await() }
        assertThat(replacement.opened.isCompleted).isFalse()
        assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isTrue()
        assertThat(fixture.toolboxSyncRequest.session.value).isEqualTo(fixture.chat.sessionId)
        withTimeout(5_000) { replacement.catalogPublished.await() }
        assertThat(replacement.peer).isEqualTo(original.peer)
        assertThat(replacement.connectNodeId).isEqualTo(original.connectNodeId)
        assertThat(original.closed).isTrue()
        assertThat(replacement.announcedCommands).containsExactly(JsonPrimitive("device.status"))
        replacement.invocation(command = "device.status", params = "{}")
        assertThat(withTimeout(500) { replacement.result.await() }["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(fixture.syncStarts).isEqualTo(2)
        reading.cancelAndJoin()
        assertThat(fixture.toolboxSyncRequest.session.value).isNull()
    }

    @Test
    fun `a second service waits for the cancelled reader to finish closing before opening`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
        }
        val first = fixture.gateway.apply { blockClose = true }
        val oldService = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(500) { first.catalogPublished.await() }

        oldService.cancel()
        withTimeout(500) { first.closeRequested.await() }
        val replacement = fixture.nextGateway().apply { requireRetirementOf = first }
        val newService = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        runCurrent()
        assertThat(replacement.opened.isCompleted).isFalse()
        assertThat(newService.isActive).isTrue()

        first.allowClose.complete(Unit)
        withTimeout(500) { replacement.catalogPublished.await() }
        assertThat(first.closed).isTrue()
        assertThat(replacement.connectNodeId).isEqualTo(first.connectNodeId)
        newService.cancelAndJoin()
    }

    @Test
    fun `reenabling the same Node resends a lost close before opening against the gateway`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
        }
        val oldGatewayLink = fixture.gateway.apply { blockClose = true }
        val oldService = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(500) { oldGatewayLink.catalogPublished.await() }

        oldService.cancel()
        withTimeout(4_000) { oldService.join() }
        assertThat(oldGatewayLink.closeRequested.isCompleted).isTrue()
        assertThat(oldGatewayLink.closed).isFalse()

        val replacement = fixture.nextGateway().apply { requireRetirementOf = oldGatewayLink }
        val newService = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(500) { replacement.catalogPublished.await() }
        assertThat(oldGatewayLink.closed).isTrue()
        assertThat(replacement.connectNodeId).isEqualTo(oldGatewayLink.connectNodeId)
        newService.cancelAndJoin()
    }

    @Test
    fun `a missing heartbeat reply reconnects the same paired Node while Matrix sync is running`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
        }
        val first = fixture.gateway.apply { supportsHeartbeat = true }
        val service = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(500) { first.catalogPublished.await() }
        runCurrent()
        assertThat(first.heartbeats).containsExactly(JsonPrimitive(0))
        advanceTimeBy(25_000)
        runCurrent()
        assertThat(first.heartbeats).containsExactly(JsonPrimitive(0), JsonPrimitive(1)).inOrder()
        assertThat(first.isActive).isTrue()

        val replacement = fixture.nextGateway().apply { supportsHeartbeat = true }
        first.answerHeartbeat = false
        advanceTimeBy(50_000)
        runCurrent()
        assertThat(first.closed).isTrue()
        assertThat(replacement.opened.isCompleted).isFalse()
        withTimeout(3_000) { replacement.catalogPublished.await() }
        runCurrent()
        assertThat(replacement.connectNodeId).isEqualTo(first.connectNodeId)
        assertThat(replacement.heartbeats).containsExactly(JsonPrimitive(0))
        service.cancelAndJoin()
    }

    @Test
    fun `the first background handshake timeout retries even while Matrix sync is running`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
        }
        val original = fixture.gateway.apply { answerOpen = false }
        val reading = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(500) { original.opened.await() }
        val replacement = fixture.nextGateway().apply {
            requireRetirementOf = original
            expiresAtMs = testScheduler.currentTime + 150_000L
        }

        advanceTimeBy(90_000)
        runCurrent()
        assertThat(fixture.status().lastFailure).isEqualTo(AssistantToolboxStatus.Failure.TimedOut)
        assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isTrue()
        assertThat(replacement.opened.isCompleted).isFalse()
        assertThat(original.connectAuth).isNull()

        withTimeout(3_000) { replacement.catalogPublished.await() }
        assertThat(replacement.peer).isEqualTo(original.peer)
        assertThat(replacement.connectAuth?.keys).containsExactly("deviceToken")
        assertThat(fixture.syncStarts).isEqualTo(2)
        reading.cancelAndJoin()
    }

    @Test
    fun `stop binding revocation and lost verification prevent retry after a transport failure`() = runTest {
        val withdraw = listOf<(Fixture) -> Unit>(
            { },
            { it.bindingSaved = false },
            { it.current = false },
            { it.nodeEnabled = false },
        )
        for ((index, revoke) in withdraw.withIndex()) {
            val fixture = Fixture(this).apply {
                bindingSaved = true
                deviceToken = "saved-device-token"
            }
            val original = fixture.gateway
            val reading = backgroundScope.launch {
                fixture.coordinator.runStandalone(fixture.binding)
            }
            withTimeout(5_000) { original.catalogPublished.await() }
            val replacement = fixture.nextGateway()
            original.disconnect(IOException("Synthetic network interruption"))
            runCurrent()
            assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isTrue()
            if (index == 0) reading.cancel() else revoke(fixture)
            withTimeout(3_000) { reading.join() }
            assertThat(replacement.opened.isCompleted).isFalse()
            assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isFalse()
            assertThat(fixture.toolboxSyncRequest.session.value).isNull()
        }
    }

    @Test
    fun `gateway rejection during recovery stops reconnecting`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
        }
        val original = fixture.gateway
        val reading = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(5_000) { original.catalogPublished.await() }
        val rejected = fixture.nextGateway().apply { rejectConnect = true }
        original.disconnect(IOException("Synthetic network interruption"))
        withTimeout(3_000) { reading.join() }
        assertThat(rejected.openCount).isEqualTo(1)
        assertThat(rejected.catalogPublished.isCompleted).isFalse()
        assertThat(fixture.status().lastFailure).isEqualTo(AssistantToolboxStatus.Failure.Rejected)
        assertThat(fixture.toolboxSyncRequest.session.value).isNull()
    }

    @Test
    fun `explicit peer close and typed verification loss are terminal even while sync is offline`() = runTest {
        val endLink = listOf<suspend (Gateway) -> Unit>(
            { it.closeFromPeer() },
            { it.disconnect(IllegalStateException("Synthetic verification loss")) },
        )
        for (end in endLink) {
            val fixture = Fixture(this).apply {
                bindingSaved = true
                deviceToken = "saved-device-token"
            }
            val original = fixture.gateway
            val reading = backgroundScope.launch {
                fixture.coordinator.runStandalone(fixture.binding)
            }
            withTimeout(5_000) { original.catalogPublished.await() }
            val replacement = fixture.nextGateway()
            fixture.syncState.value = SyncState.Offline
            end(original)
            withTimeout(500) { reading.join() }
            assertThat(replacement.opened.isCompleted).isFalse()
        }
    }

    @Test
    fun `backoff keeps retrying at the ceiling and resets after a stable usable link`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
            syncStartFailure = IOException("Synthetic network interruption")
        }
        val reading = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        runCurrent()
        for ((index, pauseMs) in listOf(2_000L, 5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L).withIndex()) {
            advanceTimeBy(pauseMs - 1)
            assertThat(fixture.syncStarts).isEqualTo(index + 1)
            advanceTimeBy(1)
            runCurrent()
            assertThat(fixture.syncStarts).isEqualTo(index + 2)
        }
        assertThat(fixture.gateway.openCount).isEqualTo(0)
        assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isTrue()

        fixture.syncStartFailure = null
        val connected = fixture.gateway.apply { expiresAtMs = testScheduler.currentTime + 120_000L }
        withTimeout(60_001) { connected.catalogPublished.await() }
        advanceTimeBy(30_000)
        assertThat(fixture.status().connection).isEqualTo(AssistantToolboxStatus.Connection.Connected)

        val replacement = fixture.nextGateway().apply { expiresAtMs = testScheduler.currentTime + 60_000L }
        connected.disconnect(IOException("Synthetic network interruption"))
        advanceTimeBy(1_999)
        assertThat(replacement.opened.isCompleted).isFalse()
        withTimeout(2_001) { replacement.catalogPublished.await() }
        assertThat(replacement.connectNodeId).isEqualTo(connected.connectNodeId)
        reading.cancelAndJoin()
    }

    @Test
    fun `standalone start and reconnect wait for available unblocked Android networking`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
            networkStatus.value = NetworkStatus.Disconnected
            networkBlocked.value = true
        }
        val reading = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        advanceTimeBy(120_000)
        fixture.networkStatus.value = NetworkStatus.Connected
        advanceTimeBy(120_000)
        assertThat(fixture.syncStarts).isEqualTo(0)
        val original = fixture.gateway.apply { expiresAtMs = testScheduler.currentTime + 60_000L }
        fixture.networkBlocked.value = false
        withTimeout(500) { original.catalogPublished.await() }

        val replacement = fixture.nextGateway()
        fixture.networkStatus.value = NetworkStatus.Disconnected
        original.disconnect(IOException("Synthetic network interruption"))
        advanceTimeBy(120_000)
        assertThat(fixture.syncStarts).isEqualTo(1)
        assertThat(replacement.opened.isCompleted).isFalse()
        replacement.expiresAtMs = testScheduler.currentTime + 60_000L
        fixture.networkStatus.value = NetworkStatus.Connected
        withTimeout(500) { replacement.catalogPublished.await() }
        assertThat(replacement.peer).isEqualTo(original.peer)
        assertThat(replacement.connectNodeId).isEqualTo(original.connectNodeId)
        reading.cancelAndJoin()
    }

    @Test
    fun `read link renews after the last acknowledgement and serves more than 128 reads`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
            deviceStatusEnabled = true
        }
        val original = fixture.gateway.apply { resultAckToHold = "read-119" }
        val reading = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(5_000) { original.catalogPublished.await() }
        repeat(120) { assertThat(original.readStatus("read-$it")["ok"]).isEqualTo(JsonPrimitive(true)) }
        val replacement = fixture.nextGateway().apply { requireRetirementOf = original }
        val rejected = original.readStatus("while-draining")
        assertThat(rejected["error"]?.jsonObject?.get("code")).isEqualTo(JsonPrimitive("NODE_NOT_READY"))
        assertThat(original.closeRequested.isCompleted).isFalse()
        assertThat(replacement.opened.isCompleted).isFalse()
        assertThat(fixture.deviceStatusReads).isEqualTo(120)
        original.releaseResultAck()
        withTimeout(5_000) { replacement.catalogPublished.await() }
        assertThat(original.closed).isTrue()
        assertThat(replacement.connectNodeId).isEqualTo(original.connectNodeId)
        assertThat(replacement.peer).isEqualTo(original.peer)
        original.invocation(id = "read-119", command = "device.status", params = "{}", recipient = replacement)
        runCurrent()
        assertThat(fixture.deviceStatusReads).isEqualTo(120)
        repeat(16) { assertThat(replacement.readStatus("read-${120 + it}")["ok"]).isEqualTo(JsonPrimitive(true)) }
        assertThat(fixture.deviceStatusReads).isEqualTo(136)
        assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isTrue()
        reading.cancelAndJoin()
    }

    @Test
    fun `stop and binding revocation prevent a replacement when the read link drains`() = runTest {
        for (stop in listOf(true, false)) {
            val fixture = Fixture(this).apply {
                bindingSaved = true
                deviceToken = "saved-device-token"
                deviceStatusEnabled = true
            }
            val original = fixture.gateway.apply { blockClose = true }
            val reading = backgroundScope.launch {
                fixture.coordinator.runStandalone(fixture.binding)
            }
            withTimeout(5_000) { original.catalogPublished.await() }
            val replacement = fixture.nextGateway()
            repeat(120) { assertThat(original.readStatus("read-$it")["ok"]).isEqualTo(JsonPrimitive(true)) }
            withTimeout(500) { original.closeRequested.await() }
            if (stop) reading.cancel() else fixture.bindingSaved = false
            original.allowClose.complete(Unit)
            withTimeout(500) { reading.join() }
            assertThat(replacement.opened.isCompleted).isFalse()
            assertThat(fixture.deviceStatusReads).isEqualTo(120)
            assertThat(fixture.toolboxSyncRequest.session.value).isNull()
        }
    }

    @Test
    fun `missing final acknowledgement uses transport recovery without replaying a read`() = runTest {
        val fixture = Fixture(this).apply {
            bindingSaved = true
            deviceToken = "saved-device-token"
            deviceStatusEnabled = true
        }
        val original = fixture.gateway.apply { resultAckToHold = "read-119" }
        val reading = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(5_000) { original.catalogPublished.await() }
        repeat(120) { assertThat(original.readStatus("read-$it")["ok"]).isEqualTo(JsonPrimitive(true)) }
        val replacement = fixture.nextGateway().apply { requireRetirementOf = original }
        advanceTimeBy(29_000)
        assertThat(original.closeRequested.isCompleted).isFalse()
        withTimeout(5_000) { replacement.catalogPublished.await() }
        assertThat(original.closed).isTrue()
        assertThat(fixture.deviceStatusReads).isEqualTo(120)
        assertThat(replacement.readStatus("new-read")["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(fixture.deviceStatusReads).isEqualTo(121)
        reading.cancelAndJoin()
    }

    @Test
    fun `missing a catalog acknowledgement recovers the same profile link without replaying any tools`() = runTest {
        for (initialCatalog in listOf(true, false)) {
            val fixture = Fixture(this).apply {
                bindingSaved = true
                deviceToken = "saved-device-token"
                visible = false
            }
            val discovery = fixture.gateway.apply {
                answerOpen = false
                foregroundScopeProof = JsonPrimitive(true)
                supportsProfileActions = true
            }
            val running = backgroundScope.launch {
                fixture.coordinator.runStandalone(fixture.binding)
            }
            withTimeout(5_000) { discovery.opened.await() }
            val original = fixture.nextGateway().apply {
                requireRetirementOf = discovery
                profileActionsProof = JsonPrimitive(true)
                catalogUpdateWithoutAck = if (initialCatalog) 1 else 2
                expiresAtMs = testScheduler.currentTime + 60_000L
            }
            discovery.challenge()
            withTimeout(5_000) { original.catalogPublished.await() }
            if (!initialCatalog) {
                assertThat(original.readStatus("before-refresh")["ok"]).isEqualTo(JsonPrimitive(true))
                fixture.mapsEnabled = false
            }
            withTimeout(5_000) { original.unacknowledgedCatalog.await() }
            val result = if (initialCatalog) {
                original.readStatus("early-status")
            } else {
                assertThat(original.readStatus("during-refresh")["ok"]).isEqualTo(JsonPrimitive(true))
                original.invokeTool("disabled-maps", "maps.search", """{"query":"Sample museum"}""")
            }
            assertThat(result.getValue("error").jsonObject["code"]).isEqualTo(JsonPrimitive("NODE_NOT_READY"))
            val readsBeforeRecovery = if (initialCatalog) 0 else 2
            assertThat(fixture.deviceStatusReads).isEqualTo(readsBeforeRecovery)

            val replacement = fixture.nextGateway().apply {
                requireRetirementOf = original
                profileActionsProof = JsonPrimitive(true)
                expiresAtMs = testScheduler.currentTime + 60_000L
            }
            advanceTimeBy(29_000)
            assertThat(original.closeRequested.isCompleted).isFalse()
            assertThat(replacement.opened.isCompleted).isFalse()
            withTimeout(6_000) { replacement.catalogPublished.await() }
            assertThat(original.closed).isTrue()
            assertThat(replacement.profileActionsRequested).isTrue()
            assertThat(replacement.connectNodeId).isEqualTo(original.connectNodeId)
            if (!initialCatalog) assertThat(replacement.catalogCommands).doesNotContain(JsonPrimitive("maps.search"))
            assertThat(fixture.actions).isEmpty()
            assertThat(fixture.deviceStatusReads).isEqualTo(readsBeforeRecovery)
            assertThat(replacement.readStatus("after-recovery")["ok"]).isEqualTo(JsonPrimitive(true))
            assertThat(fixture.deviceStatusReads).isEqualTo(readsBeforeRecovery + 1)
            running.cancelAndJoin()
        }
    }

    @Test
    fun `a read link armed during a call starts after the foreground link closes`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        fixture.deviceStatusEnabled = true
        val foreground = fixture.gateway
        val call = backgroundScope.launch {
            fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true }
        }
        withTimeout(5_000) { foreground.catalogPublished.await() }
        val reader = fixture.nextGateway()
        val reading = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        runCurrent()
        assertThat(reader.opened.isCompleted).isFalse()
        assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isTrue()
        foreground.invocation()
        assertThat(withTimeout(5_000) { foreground.result.await() }["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(fixture.actions).hasSize(1)
        call.cancelAndJoin()
        withTimeout(5_000) { reader.catalogPublished.await() }
        assertThat(foreground.closed).isTrue()
        assertThat(reader.announcedCommands).containsExactly(JsonPrimitive("device.status"))
        reading.cancelAndJoin()
    }

    @Test
    fun `read link yields to the verified call and resumes with the same node identity`() = runTest {
        val fixture = Fixture(this)
        fixture.bindingSaved = true
        fixture.deviceToken = "saved-device-token"
        fixture.deviceStatusEnabled = true
        val reader = fixture.gateway.apply {
            foregroundScopeProof = JsonPrimitive(true)
            blockClose = true
        }
        val reading = backgroundScope.launch {
            fixture.coordinator.runStandalone(fixture.binding)
        }
        withTimeout(5_000) { reader.catalogPublished.await() }
        runCurrent()
        assertThat(reader.announcedCommands).containsExactly(JsonPrimitive("device.status"))
        val foreground = fixture.nextGateway().apply { foregroundScopeProof = JsonPrimitive(true) }
        val call = backgroundScope.launch {
            fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true }
        }
        withTimeout(500) { reader.closeRequested.await() }
        assertThat(foreground.opened.isCompleted).isFalse()
        reader.allowClose.complete(Unit)
        withTimeout(5_000) { foreground.catalogPublished.await() }
        assertThat(reader.closed).isTrue()
        assertThat(foreground.announcedCommands).contains(JsonPrimitive("maps.search"))
        foreground.invocation()
        assertThat(withTimeout(5_000) { foreground.result.await() }["ok"]).isEqualTo(JsonPrimitive(true))
        assertThat(fixture.actions).hasSize(1)
        assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isTrue()

        val resumed = fixture.nextGateway()
        call.cancelAndJoin()
        withTimeout(5_000) { resumed.catalogPublished.await() }
        assertThat(foreground.closed).isTrue()
        assertThat(resumed.announcedCommands).containsExactly(JsonPrimitive("device.status"))
        assertThat(setOf(reader.connectNodeId, foreground.connectNodeId, resumed.connectNodeId)).containsExactly(JsonPrimitive("sample-node"))
        assertThat(setOf(reader.peer, foreground.peer, resumed.peer)).hasSize(1)
        reading.cancelAndJoin()
    }

    @Test
    fun `call must receive fresh boolean gateway proof before sending its commands`() = runTest {
        for (invalidProof in listOf(null, JsonPrimitive("true"))) {
            val fixture = Fixture(this)
            fixture.bindingSaved = true
            fixture.deviceToken = "saved-device-token"
            fixture.deviceStatusEnabled = true
            val reader = fixture.gateway.apply { foregroundScopeProof = JsonPrimitive(true) }
            val reading = backgroundScope.launch {
                fixture.coordinator.runStandalone(fixture.binding)
            }
            withTimeout(5_000) { reader.catalogPublished.await() }
            runCurrent()
            val foreground = fixture.nextGateway().apply {
                foregroundScopeProof = invalidProof
                answerOpen = false
            }
            val limited = CompletableDeferred<Unit>()
            val call = backgroundScope.launch {
                fixture.coordinator.runAssistant(
                    fixture.binding.sessionId, fixture.binding.roomId, onReadOnlyLink = { limited.complete(Unit) },
                ) { _, _ -> true }
            }
            withTimeout(500) { foreground.opened.await() }
            val resumed = fixture.nextGateway()
            foreground.challenge()
            // The rejected foreground link must not send even the initial connect command list.
            withTimeout(500) { limited.await() }
            assertThat(reader.closed).isTrue()
            assertThat(foreground.connectAuth).isNull()
            assertThat(foreground.catalogPublished.isCompleted).isFalse()
            assertThat(fixture.actions).isEmpty()
            call.join()
            withTimeout(5_000) { resumed.catalogPublished.await() }
            assertThat(foreground.closed).isTrue()
            assertThat(resumed.announcedCommands).containsExactly(JsonPrimitive("device.status"))
            reading.cancelAndJoin()
        }
    }

    @Test
    fun `stop or pairing revocation during the transition prevents reopening the read link`() = runTest {
        for (stop in listOf(true, false)) {
            val fixture = Fixture(this)
            fixture.bindingSaved = true
            fixture.deviceToken = "saved-device-token"
            val reader = fixture.gateway.apply {
                foregroundScopeProof = JsonPrimitive(true)
                blockClose = true
            }
            val reading = backgroundScope.launch {
                fixture.coordinator.runStandalone(fixture.binding)
            }
            withTimeout(5_000) { reader.catalogPublished.await() }
            runCurrent()
            val foreground = fixture.nextGateway().apply { foregroundScopeProof = JsonPrimitive(true) }
            val call = backgroundScope.launch {
                fixture.coordinator.runAssistant(fixture.binding.sessionId, fixture.binding.roomId) { _, _ -> true }
            }
            withTimeout(500) { reader.closeRequested.await() }
            if (stop) {
                reading.cancel()
            } else {
                fixture.bindingSaved = false
            }
            reader.allowClose.complete(Unit)
            if (stop) {
                withTimeout(5_000) { foreground.catalogPublished.await() }
            } else {
                withTimeout(500) { call.join() }
                assertThat(foreground.opened.isCompleted).isFalse()
            }
            val resumed = fixture.nextGateway()
            call.cancelAndJoin()
            withTimeout(500) { reading.join() }
            assertThat(resumed.opened.isCompleted).isFalse()
            assertThat(fixture.coordinator.observeStandalone(fixture.chat).first()).isFalse()
        }
    }

    private enum class LocationDisplay { Element, OtherApp, Hidden, LockScreen }

    private class Fixture(private val scope: TestScope) {
        val binding = OpenClawNodeBinding("@sample:example.org", "!sample:example.org", "@assistant:example.org", "SAMPLEDEVICE")
        val chat = AssistantChat(SessionId(binding.sessionId), RoomId(binding.roomId), voiceEnabled = true)
        var bindingSaved = false
        var deviceToken: String? = null
        var current = true
        var visible = true
        var allowHandoffNotification = false
        var mapsEnabled = true
        var locationEnabled = false
        var backgroundLocationEnabled = false
        var locationReads = 0
        var deviceStatusEnabled = false
        var deviceStatusReads = 0
        var chargerConfigured = false
        var nodeEnabled = true
        var syncStarts = 0
        val syncState = MutableStateFlow(SyncState.Running)
        val toolboxSyncRequest = ToolboxSyncRequest()
        var syncStartFailure: Throwable? = null
        val networkStatus = MutableStateFlow(NetworkStatus.Connected)
        val networkBlocked = MutableStateFlow(false)
        var elapsed = 0L
        var selectionReadsBeforeExpiry: Int? = null
        val actions = mutableListOf<AndroidAppLaunch>()
        var gateway = Gateway()
            private set

        fun nextGateway(): Gateway = Gateway().also { gateway = it }
        var membership = CurrentUserMembership.JOINED
        private val room = mockk<BaseRoom>(relaxed = true) {
            every { info().currentUserMembership } answers { this@Fixture.membership }
            every { identityStateChangesFlow } returns emptyFlow()
        }
        private val client = mockk<MatrixClient> {
            every { isShuttingDown } returns false
            coEvery { getRoom(RoomId(binding.roomId)) } returns room
            every { syncService } returns mockk<SyncService> {
                every { syncState } returns this@Fixture.syncState
                coEvery { startSync() } answers {
                    syncStarts++
                    syncStartFailure?.let { Result.failure(it) } ?: Result.success(Unit)
                }
            }
        }
        private val peers = mockk<AssistantNodePeerResolver> {
            coEvery { resolve(binding.sessionId, binding.roomId, binding.peerDeviceId, any()) } answers {
                selectionReadsBeforeExpiry?.let {
                    if (it == 0) {
                        elapsed = 60_000
                        selectionReadsBeforeExpiry = null
                    } else {
                        selectionReadsBeforeExpiry = it - 1
                    }
                }
                if (!current) {
                    null
                } else {
                    AssistantChat(
                    SessionId(binding.sessionId),
                    RoomId(binding.roomId),
                    voiceEnabled = true,
                    toolCapabilities = buildSet {
                        if (mapsEnabled) add("maps")
                        if (locationEnabled) addAll(listOf("location", "location.get"))
                        if (backgroundLocationEnabled) add("location.background")
                        if (deviceStatusEnabled) addAll(listOf("device", "device.status"))
                        if (chargerConfigured) add(AndroidToolCapabilities.NETWORK)
                    },
                    networkNodeEnabled = nodeEnabled,
                    goEChargerSerials = if (chargerConfigured) setOf("000123") else emptySet(),
                    deviceWifiGrants = if (chargerConfigured) setOf(AssistantWifiGrant.charger("000123", "sample-ap")) else emptySet(),
                    approvedWifiAccessPoints = if (chargerConfigured) mapOf("sample-ap" to "Sample WLAN") else emptyMap(),
                ) to binding
                }
            }
        }
        private val identities = object : OpenClawDeviceIdentityStore {
            override suspend fun loadOrCreate() = Result.success(OpenClawDeviceIdentity("sample-node", "sample-key"))
            override suspend fun signV3(claim: OpenClawDeviceAuthClaim) = Result.success(
                OpenClawDeviceProof("sample-node", "sample-key", "sample-proof", claim.signedAtMs, claim.nonce)
            )
        }
        private val tokens = object : OpenClawDeviceAuthStore {
            override suspend fun loadEntry(slot: OpenClawDeviceTokenSlot) = Result.success(
                deviceToken?.let { OpenClawDeviceAuthEntry(it, "node", emptyList(), 1) }
            )
            override suspend fun saveToken(slot: OpenClawDeviceTokenSlot, token: String, scopes: List<String>, replacesStoredToken: String?): Result<Boolean> {
                check(slot.gatewayId == binding.gatewayId && slot.role == "node" && scopes.isEmpty())
                deviceToken = token
                return Result.success(true)
            }
            override suspend fun clearToken(slot: OpenClawDeviceTokenSlot, onlyIfToken: String?) = Result.success(false)
        }
        private val store = object : OpenClawNodeBindingStore {
            override suspend fun load() = Result.success(binding.takeIf { bindingSaved })
            override suspend fun save(binding: OpenClawNodeBinding): Result<Unit> {
                check(binding == this@Fixture.binding)
                bindingSaved = true
                return Result.success(Unit)
            }
        }
        private val surface = AssistantToolSurface(AndroidToolLauncherFactory { isVisible ->
            object : AndroidToolLauncher {
                override fun isInteractive() = isVisible()
                override fun isAppAvailable(packageName: String) = packageName == "com.google.android.apps.maps"
                override fun submit(action: AndroidAppLaunch): AndroidToolResult {
                    check(isInteractive())
                    actions.add(action)
                    return AndroidToolResult.Success(buildJsonObject { put("status", "submitted") })
                }
            }
        }, mockk(relaxed = true) {
            every { showAppHandoff(any(), any()) } answers { allowHandoffNotification }
        }).apply { bind(this) { visible } }

        suspend fun approveHandoff() {
            val pending = withTimeout(5_000) { surface.androidHandoff.filterNotNull().first() }
            surface.answerAndroidHandoff(pending, approved = true) { true }
        }

        fun showReplacementSurface() = surface.bind(Any()) { visible }

        fun setElementWindowVisible(visible: Boolean) {
            if (visible) surface.bindElementWindow(this) { true } else surface.unbindElementWindow(this)
        }

        private val location = object : AndroidToolModule {
            override val capability = "location"
            override val definitions = listOf(AndroidToolDefinition("location.get", "Read location once", JsonObject(emptyMap())))
            override fun isAvailable(launcher: AndroidToolLauncher) = true

            override suspend fun execute(
                command: String,
                params: JsonObject,
                launcher: AndroidToolLauncher,
                grants: suspend () -> Set<String>,
            ): AndroidToolResult {
                locationReads++
                return AndroidToolResult.Success(JsonObject(emptyMap()))
            }
        }
        private val deviceStatus = object : AndroidToolModule {
            override val capability = "device"
            override val definitions = listOf(AndroidToolDefinition("device.status", "Read device status", JsonObject(emptyMap()), requiresForeground = false))
            override fun isAvailable(launcher: AndroidToolLauncher) = true
            override suspend fun execute(
                command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>,
            ): AndroidToolResult {
                deviceStatusReads++
                return AndroidToolResult.Success(JsonObject(emptyMap()))
            }
        }
        private val chargerStatus = object : AndroidToolModule {
            override val capability = AndroidToolCapabilities.NETWORK
            override val definitions = listOf(AndroidToolDefinition(
                AndroidToolCapabilities.NETWORK_DEVICE_READ_V2, "Read charger status", JsonObject(emptyMap()),
                requiresForeground = false, enabledWithLegacyGroup = true,
            ))
            override fun isAvailable(launcher: AndroidToolLauncher) = true

            override suspend fun execute(
                command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>,
            ): AndroidToolResult = error("Unadvertised charger command must never execute")
        }

        val coordinator = AssistantNodeCoordinator(
            peers,
            mockk<MatrixClientProvider> { coEvery { getOrRestore(SessionId(binding.sessionId)) } returns Result.success(client) },
            EncryptedDeviceChannelFactory { _, peer, types ->
                check(types == setOf(MatrixNodeCarrier.EVENT_TYPE))
                gateway.peer = peer
                gateway
            },
            identities,
            tokens,
            store,
            DefaultAndroidToolbox(setOf(GoogleMapsToolModule(), location, deviceStatus, chargerStatus), scope.testCoroutineDispatchers()),
            mockk { every { excludedStandardCatalogCommands(any()) } returns emptySet() },
            surface,
            mockk<AssistantNodeClock> { every { elapsedRealtimeMs() } answers { maxOf(scope.testScheduler.currentTime, elapsed) } },
            mockk {
                every { current() } returns null
                every { observe() } returns mockk(relaxed = true)
            },
            toolboxSyncRequest,
            mockk<NetworkMonitor> {
                every { connectivity } returns networkStatus
                every { isNetworkBlocked } returns networkBlocked
            },
            mockk { every { resolve(any()) } returns kotlinx.serialization.json.buildJsonObject {} },
        )

        suspend fun status() = coordinator.observeStatus(chat).first()

        suspend fun pair(): AssistantNodePairing.Outcome {
            val code = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"url":"wss://example.org","bootstrapToken":"synthetic-bootstrap"}""".toByteArray()
            )
            return coordinator.pair(binding.sessionId, binding.roomId, binding.peerDeviceId, code)
        }
    }

    private class Gateway : EncryptedDeviceChannel {
        var peer: MatrixDevicePeer? = null
        var connectAuth: JsonObject? = null
        var connectNodeId: JsonPrimitive? = null
        var foregroundScopeProof: JsonPrimitive? = null
        var supportsProfileActions = false
        var profileActionsProof: JsonPrimitive? = null
        var profileActionsRequested = false
        var announcedCommands: JsonArray? = null
        var catalogCommands = emptyList<JsonPrimitive>()
        var rejectConnect = false
        var operatorHello = false
        var skipSequence = false
        var answerOpen = true
        var supportsHeartbeat = false
        var answerHeartbeat = true
        val heartbeats = mutableListOf<JsonPrimitive>()
        var openCount = 0
        var closed = false
        var blockClose = false
        var requireRetirementOf: Gateway? = null
        var resultAckToHold: String? = null
        var catalogUpdateWithoutAck: Int? = null
        var expiresAtMs: Long? = 60_000L
        override val isActive: Boolean get() = !closed && !detached.isCompleted
        val opened = CompletableDeferred<Unit>()
        val catalogPublished = CompletableDeferred<Unit>()
        val unacknowledgedCatalog = CompletableDeferred<Unit>()
        val result = CompletableDeferred<JsonObject>()
        private val replies = Channel<JsonObject>(Channel.UNLIMITED)
        private var heldResultRequest: JsonObject? = null
        val detached = CompletableDeferred<Unit>()
        val closeRequested = CompletableDeferred<Unit>()
        val allowClose = CompletableDeferred<Unit>()
        private val subscribed = CompletableDeferred<Unit>()
        private val input = Channel<EncryptedDeviceMessage>(64)
        private var envelope: JsonObject? = null
        private var seq = 0L
        private var catalogUpdates = 0
        override val messages: Flow<EncryptedDeviceMessage> = flow {
            subscribed.complete(Unit)
            try {
                for (message in input) emit(message)
            } finally {
                detached.complete(Unit)
            }
        }

        override suspend fun awaitReady() = subscribed.await()

        fun disconnect(cause: Throwable? = null) {
            input.close(cause)
        }

        suspend fun closeFromPeer() {
            val close = JsonObject(checkNotNull(envelope) + ("kind" to JsonPrimitive("close")))
            input.send(EncryptedDeviceMessage(MatrixNodeCarrier.EVENT_TYPE, close.toString()))
        }

        override suspend fun send(eventType: String, contentJson: String): Result<Unit> {
            check(subscribed.isCompleted && eventType == MatrixNodeCarrier.EVENT_TYPE)
            val value = Json.parseToJsonElement(contentJson) as JsonObject
            when (value["kind"]) {
                JsonPrimitive("heartbeat") -> {
                    check(supportsHeartbeat && value["link_id"] == envelope?.get("link_id"))
                    heartbeats.add(value.getValue("seq") as JsonPrimitive)
                    if (answerHeartbeat) input.send(EncryptedDeviceMessage(MatrixNodeCarrier.EVENT_TYPE, contentJson))
                }
                JsonPrimitive("open") -> {
                    check(requireRetirementOf?.closed != false) { "The gateway still has the previous link." }
                    openCount++
                    profileActionsRequested = value["profile_actions"] == JsonPrimitive(true)
                    envelope = JsonObject(value - "profile_actions")
                    opened.complete(Unit)
                    if (answerOpen) challenge()
                }
                JsonPrimitive("close") -> {
                    yield()
                    check(isActive) { "SDK receive flow has already closed" }
                    if (value["link_id"] != envelope?.get("link_id")) {
                        requireRetirementOf?.let { previous ->
                            if (value["link_id"] == previous.envelope?.get("link_id")) previous.closed = true
                        }
                        return Result.success(Unit)
                    }
                    closeRequested.complete(Unit)
                    if (blockClose) allowClose.await()
                    closed = true
                }
                JsonPrimitive("frame") -> {
                    val native = value["frame"]!!.jsonObject
                    when (native["method"]) {
                        JsonPrimitive("connect") -> {
                            val params = native["params"]!!.jsonObject
                            check(params["client"]!!.jsonObject["id"] == JsonPrimitive("node-host") && params["caps"] == null)
                            connectAuth = params["auth"]!!.jsonObject
                            connectNodeId = params["device"]!!.jsonObject["id"] as JsonPrimitive
                            announcedCommands = params["commands"] as JsonArray
                            if (skipSequence) seq++
                            ack(native, buildJsonObject {
                                put("type", "hello-ok")
                                put("protocol", 4)
                                if (connectAuth!!.containsKey("bootstrapToken")) {
                                    put("features", Json.parseToJsonElement("""{"methods":[],"events":[]}"""))
                                }
                                put("auth", buildJsonObject {
                                    put("role", if (operatorHello) "operator" else "node")
                                    put("scopes", Json.parseToJsonElement("[]"))
                                    put("deviceToken", "synthetic-device-token")
                                })
                            }, ok = !rejectConnect)
                        }
                        JsonPrimitive("node.pluginTools.update") -> {
                            check(connectAuth!!.containsKey("deviceToken"))
                            catalogCommands = native["params"]!!.jsonObject.getValue("tools").jsonArray.map { it.jsonObject.getValue("command") as JsonPrimitive }
                            if (++catalogUpdates == catalogUpdateWithoutAck) {
                                unacknowledgedCatalog.complete(Unit)
                            } else {
                                ack(native, JsonObject(emptyMap()))
                            }
                            catalogPublished.complete(Unit)
                        }
                        JsonPrimitive("node.invoke.result") -> {
                            val reply = native["params"]!!.jsonObject
                            result.complete(reply)
                            replies.send(reply)
                            if ((reply["id"] as? JsonPrimitive)?.content == resultAckToHold) {
                                heldResultRequest = native
                            } else {
                                ack(native, JsonObject(emptyMap()))
                            }
                        }
                        else -> Unit
                    }
                }
                else -> Unit
            }
            return Result.success(Unit)
        }

        suspend fun invocation(
            id: String = "sample-invoke",
            command: String = "maps.search",
            params: String = """{"query":"Sample museum"}""",
            recipient: Gateway = this,
        ) = frame(buildJsonObject {
            put("type", "event")
            put("event", "node.invoke.request")
            put("payload", buildJsonObject {
                put("id", id)
                put("nodeId", "sample-node")
                put("command", command)
                put("paramsJSON", params)
            })
        }, recipient)

        suspend fun readStatus(id: String): JsonObject = invokeTool(id, "device.status", "{}")

        suspend fun invokeTool(id: String, command: String, params: String): JsonObject {
            invocation(id, command, params)
            return withTimeout(500) { replies.receive() }.also { check(it["id"] == JsonPrimitive(id)) }
        }

        suspend fun releaseResultAck() {
            ack(checkNotNull(heldResultRequest), JsonObject(emptyMap()))
            heldResultRequest = null
        }

        suspend fun challenge() = frame(buildJsonObject {
            put("type", "event")
            put("event", "connect.challenge")
            put("payload", buildJsonObject {
                put("nonce", "sample-nonce")
                put("ts", 1234)
                foregroundScopeProof?.let { put("matrixForegroundCallsOnly", it) }
                if (supportsProfileActions) put("matrixSupportsProfileActions", true)
                if (supportsHeartbeat) put("matrixCarrierHeartbeat", true)
                profileActionsProof?.let { put("matrixProfileActions", it) }
            })
        })

        private suspend fun ack(request: JsonObject, payload: JsonObject, ok: Boolean = true) = frame(buildJsonObject {
            put("type", "res")
            put("id", checkNotNull(request["id"]))
            put("ok", ok)
            put("payload", payload)
        })

        private suspend fun frame(value: JsonObject, recipient: Gateway = this) {
            val base = checkNotNull(envelope)
            val expiry = if (value["event"] == JsonPrimitive("node.invoke.request")) {
                expiresAtMs?.let { mapOf("expires_at_ms" to JsonPrimitive(it)) }.orEmpty()
            } else {
                emptyMap()
            }
            val content = JsonObject(base + mapOf("kind" to JsonPrimitive("frame"), "seq" to JsonPrimitive(seq++), "frame" to value) + expiry)
            recipient.input.send(EncryptedDeviceMessage(MatrixNodeCarrier.EVENT_TYPE, content.toString()))
        }
    }
}

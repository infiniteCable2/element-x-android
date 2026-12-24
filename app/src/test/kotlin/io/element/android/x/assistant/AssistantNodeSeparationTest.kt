/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantWifiGrant
import org.junit.Test

class AssistantNodeSeparationTest {
    private val room = RoomId("!assistant:example.org")
    private val peer = UserId("@assistant:example.org")
    private val requestId = "bc7d113652ef45ae919cfacec745449b"

    @Test
    fun `a capability reply has to match the room and fresh request`() {
        val response = """{"v":1,"kind":"response","room_id":"${room.value}","request_id":"$requestId","assistant":true}"""
        assertThat(AssistantCapabilityEvent.isResponse(response, room, requestId)).isTrue()
        assertThat(AssistantCapabilityEvent.isResponse(response, room, "0123456789abcdef0123456789abcdef")).isFalse()
        assertThat(AssistantCapabilityEvent.isResponse(response, RoomId("!other:example.org"), requestId)).isFalse()
        assertThat(AssistantCapabilityEvent.isResponse(response.replace("true", "\"true\""), room, requestId)).isFalse()
        assertThat(AssistantCapabilityEvent.isResponse(AssistantCapabilityEvent.request(room, requestId), room, requestId)).isFalse()
    }

    @Test
    fun `only a matching state sender and key can supply a full event hint`() {
        val event = """
            {"type":"${AssistantCapabilityEvent.TYPE}","sender":"${peer.value}","state_key":"${peer.value}",
             "content":{"v":1,"device_id":"BOTDEVICE"}}
        """.trimIndent()
        assertThat(AssistantCapabilityEvent.deviceHint(event, peer)).isEqualTo("BOTDEVICE")
        assertThat(AssistantCapabilityEvent.deviceHint(event.replaceFirst(peer.value, "@other:example.org"), peer)).isNull()
        assertThat(AssistantCapabilityEvent.deviceHint(event.replace("BOTDEVICE", "*"), peer)).isNull()
    }

    @Test
    fun `Node grants keep the approved plugin and exclude disabled Toolbox tools`() {
        val network = AndroidToolCapabilities.NETWORK
        val background = AndroidToolCapabilities.LOCATION_BACKGROUND
        val sensor = AndroidToolCapabilities.DEVICE_GYROSCOPE
        val disabledChargerRead = "${AndroidToolCapabilities.NETWORK_DEVICE_READ_V2}.disabled"
        val chat = AssistantChat(
            sessionId = SessionId("@owner:example.org"),
            roomId = room,
            voiceEnabled = false,
            toolCapabilities = setOf(network, AndroidToolCapabilities.LOCATION, background, sensor, disabledChargerRead),
            goEChargerSerials = setOf("012345"),
            approvedWifiAccessPoints = mapOf("ap1" to "Mesh", "ap2" to "Mesh"),
            deviceWifiGrants = setOf(AssistantWifiGrant.charger("012345", "ap1")),
            networkNodeEnabled = true,
            toolboxEnabled = false,
        )
        assertThat(chat.hasChargerAt("ap1")).isTrue()
        assertThat(chat.hasChargerAt("ap2")).isFalse()
        assertThat(chat.copy(deviceWifiGrants = emptySet()).effectiveToolGrants()).doesNotContain(network)
        assertThat(chat.copy(approvedWifiAccessPoints = emptyMap()).effectiveToolGrants()).doesNotContain(network)
        assertThat(chat.copy(goEChargerSerials = setOf("123456")).effectiveToolGrants()).doesNotContain(network)
        assertThat(chat.effectiveToolGrants())
            .containsExactly(network, disabledChargerRead, AndroidToolCapabilities.DEVICE, "device.status")
        assertThat(chat.copy(toolboxEnabled = true).effectiveToolGrants()).containsAtLeast(background, sensor)
        val paused = chat.copy(networkAccessEnabled = false, toolboxEnabled = true)
        assertThat(paused.effectiveToolGrants()).containsAtLeast(background, sensor)
        assertThat(paused.effectiveToolGrants()).doesNotContain(network)
        assertThat(paused.copy(networkAccessEnabled = true).effectiveToolGrants()).contains(network)
        assertThat(chat.copy(networkNodeEnabled = false).effectiveToolGrants())
            .containsExactly(AndroidToolCapabilities.DEVICE, "device.status")
    }
}

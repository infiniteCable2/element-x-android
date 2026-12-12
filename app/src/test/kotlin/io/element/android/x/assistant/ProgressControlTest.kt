// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.preferences.api.store.ProgressStop
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class ProgressControlTest {
    private val room = RoomId("!room:example.org")
    private val sub = "abba".repeat(8)

    @Test
    fun `v2 must be explicitly advertised and older peers keep their original four fields`() {
        assertThat(AssistantCapabilityEvent.supportsProgressV2("""{"progress_v1":true}""")).isFalse()
        assertThat(AssistantCapabilityEvent.supportsProgressV2("""{"progress_v2":"true"}""")).isFalse()
        assertThat(AssistantCapabilityEvent.supportsProgressV2("""{"progress_v2":true}""")).isTrue()
        val legacy = Json.parseToJsonElement(progressRequest(room, sub, true)).jsonObject
        assertThat(legacy.keys).containsExactly("kind", "v", "room_id", "subscription_id")
        assertThat(legacy["v"]).isEqualTo(JsonPrimitive(1))
        val current = Json.parseToJsonElement(progressRequest(room, sub, false, 2)).jsonObject
        assertThat(current["v"]).isEqualTo(JsonPrimitive(2))
        assertThat(current["kind"]).isEqualTo(JsonPrimitive("unsubscribe"))
        assertThat(current.keys).isEqualTo(legacy.keys)
    }

    @Test
    fun `stop addresses an exact turn and optionally its thread without sending draft or session data`() {
        val command = ProgressStop(sub, "\$request", "1234567890abcdef".repeat(2), null, "c".repeat(32))
        val cancel = Json.parseToJsonElement(cancelRequest(room, command)).jsonObject
        assertThat(cancel.keys).containsExactly("v", "kind", "subscription_id", "request_event_id", "turn_id", "room_id", "cancel_id")
        assertThat(cancel["v"]).isEqualTo(JsonPrimitive(2))
        assertThat(cancel["kind"]).isEqualTo(JsonPrimitive("cancel"))
        assertThat(cancel["room_id"]).isEqualTo(JsonPrimitive(room.value))
        assertThat(cancel["turn_id"]).isEqualTo(JsonPrimitive(command.turn))
        assertThat(cancel["request_event_id"]).isEqualTo(JsonPrimitive(command.request))
        assertThat(cancel["subscription_id"]).isEqualTo(JsonPrimitive(sub))
        assertThat(cancel["cancel_id"]).isEqualTo(JsonPrimitive(command.cancelId))
        val threaded = ProgressStop(sub, command.request, command.turn, "\$thread", command.cancelId)
        val raw = Json.parseToJsonElement(cancelRequest(room, threaded)).jsonObject
        assertThat(raw["thread_id"]).isEqualTo(JsonPrimitive("\$thread"))
    }
}

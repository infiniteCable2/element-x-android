// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.preferences.api.store.ProgressQuery
import io.element.android.libraries.preferences.api.store.ProgressStop
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class ProgressControlTest {
    private val room = RoomId("!room:example.org")
    private val sub = "abba".repeat(8)

    @Test
    fun `only the current protocol can be negotiated`() {
        assertThat(AssistantCapabilityEvent.supportsProgress("""{"progress":true}""")).isTrue()
        for (invalid in listOf(
            """{"progress_v1":true,"progress_v2":true,"progress_v3":true}""",
            """{"progress":"true"}""", """{"progress":1}""", """{"progress":false}""", "{}",
        )) {
            assertThat(AssistantCapabilityEvent.supportsProgress(invalid)).isFalse()
        }
        assertThat(io.element.android.libraries.preferences.api.store.AssistantProgressWire.TYPE).isEqualTo("io.openclaw.progress")
        val subscribe = Json.parseToJsonElement(progressRequest(room, sub, true)).jsonObject
        assertThat(subscribe.keys).containsExactly("kind", "v", "room_id", "subscription_id")
        assertThat(subscribe["v"]).isEqualTo(JsonPrimitive(1))
        val current = Json.parseToJsonElement(progressRequest(room, sub, false)).jsonObject
        assertThat(current["v"]).isEqualTo(JsonPrimitive(1))
        assertThat(current["kind"]).isEqualTo(JsonPrimitive("unsubscribe"))
        assertThat(current.keys).isEqualTo(subscribe.keys)
    }

    @Test
    fun `details request is read only and addresses one step and offset`() {
        val query = ProgressQuery("\$request", "1234567890abcdef".repeat(2), "\$root", 1, "s1", "bcda".repeat(8), 3)
        val data = Json.parseToJsonElement(detailsRequest(room, sub, query)).jsonObject
        assertThat(data.keys).containsExactly(
            "room_id", "subscription_id", "kind", "v", "request_event_id", "turn_id", "thread_id", "phase", "step_id", "detail_id", "offset",
        )
        assertThat(data["v"]).isEqualTo(JsonPrimitive(1))
        assertThat(data["kind"]).isEqualTo(JsonPrimitive("details"))
        assertThat(data["offset"]).isEqualTo(JsonPrimitive(3))
        assertThat(data["step_id"]).isEqualTo(JsonPrimitive("s1"))
        assertThat(data["thread_id"]).isEqualTo(JsonPrimitive("\$root"))
        assertThat(data["detail_id"]).isEqualTo(JsonPrimitive(query.nonce))
    }

    @Test
    fun `stop addresses an exact turn and optionally its thread without sending draft or session data`() {
        val command = ProgressStop(sub, "\$request", "1234567890abcdef".repeat(2), null, "c".repeat(32))
        val cancel = Json.parseToJsonElement(cancelRequest(room, command)).jsonObject
        assertThat(cancel.keys).containsExactly("v", "kind", "subscription_id", "request_event_id", "turn_id", "room_id", "cancel_id")
        assertThat(cancel["v"]).isEqualTo(JsonPrimitive(1))
        assertThat(cancel["kind"]).isEqualTo(JsonPrimitive("cancel"))
        assertThat(cancel["room_id"]).isEqualTo(JsonPrimitive(room.value))
        assertThat(cancel["turn_id"]).isEqualTo(JsonPrimitive(command.turn))
        assertThat(cancel["request_event_id"]).isEqualTo(JsonPrimitive(command.request))
        assertThat(cancel["subscription_id"]).isEqualTo(JsonPrimitive(sub))
        assertThat(cancel["cancel_id"]).isEqualTo(JsonPrimitive(command.cancelId))
        val threaded = ProgressStop(sub, command.request, command.turn, "\$thread", command.cancelId)
        val raw = Json.parseToJsonElement(cancelRequest(room, threaded)).jsonObject
        assertThat(raw["v"]).isEqualTo(JsonPrimitive(1))
        assertThat(raw["thread_id"]).isEqualTo(JsonPrimitive("\$thread"))
    }
}

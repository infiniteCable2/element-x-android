// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class ProgressV3Test {
    private val sub = "abba".repeat(8)
    private val protocol = ProgressProtocol("!room:example.org", null)
    private val data = Json.parseToJsonElement(checkNotNull(javaClass.getResource("/nova-progress-v3.json")).readText()).jsonObject
    private val wire = data.getValue("snapshot").toString()

    private fun event(key: String) = """{"type":"m.room.message","content":${data[key]}}"""

    @Test
    fun `native sender fixture keeps details across comment and answer without repeating legacy steps`() {
        val live = checkNotNull(protocol.snapshot(wire, sub, 3))
        val comment = checkNotNull(protocol.summary(event("comment")))
        val answer = checkNotNull(protocol.summary(event("answer")))
        assertThat(live.parallel).isEqualTo(1)
        assertThat(live.cancellable).isTrue()
        assertThat(comment.steps).hasSize(2)
        assertThat(comment.cancellable).isFalse()
        assertThat(live.steps.first().parameters).containsExactly("count", JsonPrimitive(3))
        assertThat(comment.steps.first().parameters).isEqualTo(live.steps.first().parameters)
        assertThat(answer.steps.single().id).isEqualTo(live.steps.last().id)
        assertThat(answer.steps.single().error).isEqualTo(WorkError.TIMEOUT)
        assertThat(answer.steps.single().redacted).isTrue()
        assertThat(protocol.snapshot(wire, sub, 2)).isNull()
        val ack = data.getValue("cancel_result").toString()
        assertThat(protocol.stopResult(ack, sub, 3)).isNotNull()
        assertThat(protocol.stopResult(ack, sub, 2)).isNull()
        assertThat(protocol.stopResult(ack, "f".repeat(32), 3)).isNull()
    }

    @Test
    fun `definition supplies label and key even for a newly installed tool with no client entry`() {
        val fresh = wire.replace("web_search", "new_sensor").replace("Websuche", "Sensor prüfen")
            .replace("web.search", "tool")
            .replace(""","redacted":true""", "")
            .replace(""""count":3""", """"low":-10000,"high":10000,"active":true,"delta":-1.25""")
        val item = checkNotNull(protocol.snapshot(fresh, sub, 3)).steps.first()
        assertThat(item.action).isEqualTo("Sensor prüfen")
        assertThat(item.tool).isEqualTo("new_sensor")
        assertThat(item.parameters["active"]).isEqualTo(JsonPrimitive(true))
        assertThat(item.parameters["delta"]).isEqualTo(JsonPrimitive(-1.25))
        assertThat(item.redacted).isFalse()
    }

    @Test
    fun `a step can gain a label and simultaneous uses of the same tool remain distinct`() {
        val template = data.getValue("snapshot").jsonObject
        fun phase(revision: Int, vararg items: String): ProgressPhase {
            val payload = JsonObject(template + mapOf(
                "rev" to JsonPrimitive(revision),
                "steps" to JsonArray(items.map { Json.parseToJsonElement(it) }),
            ))
            return checkNotNull(protocol.snapshot(payload.toString(), sub, 3))
        }

        val start = """{"id":"s1","kind":"tool","state":"running"}"""
        val named = """{"id":"s1","kind":"tool","state":"running","tool":"thermostat_status","action":"Thermostat Status"}"""
        val other = named.replace("s1", "s2")
        val store = ProgressLedger()
        store.accept(phase(1, start), 0)
        store.accept(phase(2, named), 100)
        val parallel = phase(3, named, other)
        store.accept(parallel, 200)
        assertThat(store.visible(700).values.single().single().parallel).isEqualTo(2)
        store.accept(phase(4, named, other.replace("running", "completed")), 800)
        store.accept(phase(5, named.replace("running", "failed"), other.replace("running", "completed")), 900)
        store.accept(parallel, 1000)
        val current = store.visible(1200).values.single().single()
        assertThat(current.parallel).isEqualTo(0)
        assertThat(current.steps.map { it.id }).containsExactly("s1", "s2").inOrder()
        assertThat(current.steps.map { it.state }).containsExactly(WorkState.FAILED, WorkState.COMPLETED).inOrder()
    }

    @Test
    fun `invalid details never downgrade to older summary or expose arbitrary content`() {
        val literal = wire.replace("\"web_fetch\"", "\"exec\",\"language\":\"shell\",\"detail\":\"git status\"")
        assertThat(checkNotNull(protocol.snapshot(literal, sub, 3)).steps.last().detail).isNull()
        val bad = listOf(
            "null", "[]", "false", """{"q":"secret"}""", """{"q":null}""", """{"a":{"b":1}}""", """{"id":[1]}""",
            """{"A":0}""", """{"a":10001}""", """{"a":-10001}""", """{"a":1e9876}""",
            """{"a":1,"b":2,"c":3,"d":4,"e":5}""", """{"a":1.0e500}""",
        )
        for (invalid in bad) {
            assertThat(protocol.snapshot(wire.replace("""{"count":3}""", invalid), sub, 3)).isNull()
        }
        assertThat(protocol.summary(event("answer").replace("timeout", "private text"))).isNull()
        assertThat(protocol.snapshot(wire.replace(""""redacted":true""", """"redacted":false"""), sub, 3)).isNull()
        assertThat(protocol.snapshot(wire.replace(""""redacted":true""", """"error_kind":"timeout""""), sub, 3)).isNull()
        assertThat(protocol.snapshot(wire.replace(""""v":3""", """"v":2"""), sub, 2)).isNull()
    }
}

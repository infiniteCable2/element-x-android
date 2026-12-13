// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import com.google.common.truth.Truth.assertThat
import io.element.android.features.messages.impl.timeline.aTimelineItemEvent
import io.element.android.libraries.matrix.api.timeline.item.TimelineItemDebugInfo
import io.element.android.libraries.matrix.api.timeline.item.event.MatrixAssistantNotice
import io.element.android.libraries.preferences.api.store.ProgressQuery
import io.element.android.libraries.preferences.api.store.ProgressReply
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class ExecutionRecordTest {
    private val room = "!room:example.org"
    private val sub = "abba".repeat(8)
    private val query = ProgressQuery("\$request", "1234567890abcdef".repeat(2), null, 1, "s1", "bcda".repeat(8), 0)
    private val fixture = Json.parseToJsonElement(checkNotNull(javaClass.getResource("/nova-progress-details.json")).readText()).jsonObject
    private val raw = fixture.getValue("details_result").toString()
    private fun decode(json: String) = ExecutionRecord.decode(room, query, ProgressReply(sub, json))
    private val protocol = ProgressProtocol(room, null)

    @Test
    fun `a localised action has optional evidence and typed units`() {
        val wire = fixture.getValue("snapshot").toString()
        val snapshot = checkNotNull(protocol.snapshot(wire, sub))
        assertThat(snapshot.title).isEqualTo("Heizung prüfen")
        val item = snapshot.steps.single()
        assertThat(item.actionDe).isEqualTo("Thermostat einstellen")
        assertThat(item.action).isEqualTo("Adjust thermostat")
        assertThat(item.labels["temperature_c"]).isEqualTo(ParameterLabel("Temperature", "Temperatur", "°C"))
        assertThat(item.hasDetails).isTrue()
        assertThat(protocol.snapshot(wire.replace("°C", "x".repeat(13)), sub)).isNull()
        assertThat(protocol.snapshot(wire.replace("Heizung prüfen", "x".repeat(201)), sub)).isNull()
        assertThat(protocol.snapshot(wire.replaceFirst("temperature_c", "secret"), sub)).isNull()
        assertThat(protocol.snapshot(wire.replace("Heizung prüfen", "ab\\u202e"), sub)).isNull()
    }

    @Test
    fun `technical data is accepted only for the exact page and verified turn`() {
        val page = checkNotNull(decode(raw))
        assertThat(page.status).isEqualTo(Availability.OK)
        assertThat(page.entries.map { it.kind }).containsExactly(Evidence.REQUESTED, Evidence.RESULT).inOrder()
        for (field in listOf("room_id", "step_id", "detail_id", "turn_id", "subscription_id", "phase", "request_event_id", "offset")) {
            assertThat(decode(raw.replace(field, "different"))).isNull()
        }
        assertThat(decode(raw.replace("details_result", "snapshot"))).isNull()
        assertThat(decode(raw.replace("temperature_c=20.5", "x".repeat(1025)))).isNull()
        assertThat(decode(raw.replace("\"offset\":0", "\"offset\":0,\"thread_id\":\"\$root\""))).isNull()
        assertThat(decode(raw.replace("\"status\":\"ok\"", "\"status\":\"denied\""))).isNull()
        val paged = raw.dropLast(1) + ""","next_offset":2,"truncated":true}"""
        assertThat(decode(paged)?.next).isEqualTo(2)
        assertThat(decode(paged)?.truncated).isTrue()
        assertThat(decode(paged.replace("offset\":2", "offset\":3"))).isNull()
        val warning = raw.replace("\"requested\"", "\"warning\",\"masked\":true").replace("temperature_c=20.5", "[redacted]\\u202e")
        assertThat(decode(warning)?.entries?.first()?.text).isEqualTo("[redacted][U+202E]")
        assertThat(decode(warning)?.entries?.first()?.masked).isTrue()
        for (state in listOf("expired", "denied", "unavailable")) {
            val packet = raw.substringBefore("\"status\"") + "\"status\":\"$state\"}"
            assertThat(decode(packet)?.status?.name?.lowercase()).isEqualTo(state)
        }
    }

    @Test
    fun gatewayWeatherExampleSeparatesObjectiveModelTimingAndEvidence() {
        val content = checkNotNull(javaClass.getResource("/nova-progress-weather.json")).readText()
        val data = Json.parseToJsonElement(content).jsonObject
        val live = checkNotNull(protocol.snapshot(data.getValue("snapshot").toString(), sub))
        val receipt = data.getValue("summary")
        val history = """{"type":"m.room.message","content":{"msgtype":"m.text","$PROGRESS_KEY":$receipt}}"""
        val summary = checkNotNull(protocol.summary(history))
        assertThat(summary.title).isEqualTo("Wettervorhersage prüfen")
        assertThat(live.steps).isEqualTo(summary.steps)
        assertThat(summary.durationMs).isEqualTo(230L)
        val model = summary.steps.first()
        assertThat(model.kind).isEqualTo(WorkKind.WORK)
        assertThat(model.actionDe).isEqualTo("Modellverarbeitung")
        assertThat(model.durationMs).isEqualTo(25L)
        assertThat(model.hasDetails).isFalse()
        val tool = summary.steps.last()
        assertThat(tool.tool).isEqualTo("exec")
        assertThat(tool.actionDe).isEqualTo("Befehl ausführen")
        assertThat(tool.exitCode).isEqualTo(0)
        val details = data.getValue("details_result").toString()
        assertThat(decode(details)).isNull()
        val request = ProgressQuery(query.request, query.turn, null, 1, tool.id, query.nonce, 0)
        val page = checkNotNull(ExecutionRecord.decode(room, request, ProgressReply(sub, details)))
        val started = page.entries.single { it.kind == Evidence.STARTED }
        assertThat(started.text).contains("curl")
        assertThat(started.text).contains("api.open-meteo.com")
        assertThat(started.masked).isTrue()
        assertThat(page.entries.single { it.kind == Evidence.OUTPUT }.text).contains("HTTP 200")
        assertThat(page.entries.last().kind).isEqualTo(Evidence.RESULT)
    }

    @Test
    fun aHiddenRequestDoesNotHideTheRecordedProcessOrItsOutput() {
        val records = """[
            {"kind":"requested","at_ms":10,"masked":true,"text":"[redacted]"},
            {"kind":"started","at_ms":11,"masked":true,"text":"host curl https://weather.example/[redacted]"},
            {"kind":"output","at_ms":12,"text":"200"},
            {"kind":"finished","at_ms":13,"text":"completed exit=0"}
        ]"""
        val response = raw.substringBefore("\"entries\":") + "\"entries\":" + records + "}"
        val entries = checkNotNull(decode(response)).entries
        assertThat(entries.map { it.fullyMasked }).containsExactly(true, false, false, false).inOrder()
        assertThat(entries[1].masked).isTrue()
        assertThat(entries[1].text).contains("weather.example")
        assertThat(entries[2].text).isEqualTo("200")
        assertThat(entries.last().kind).isEqualTo(Evidence.FINISHED)
        assertThat(decode(response.replace("\"v\":1", "\"v\":3"))).isNull()
    }

    @Test
    fun `one trusted read extracts a question and its activity without a second SDK lookup`() {
        val summary = fixture.getValue("summary").toString()
        val notice = """{"version":1,"type":"question.request","id":"fixture"}"""
        val content = """{"msgtype":"m.text","com.openclaw.question":$notice,"$PROGRESS_KEY":$summary}"""
        val packet = """{"type":"m.room.message","content":$content}"""
        var checks = 0
        var reads = 0
        val event = aTimelineItemEvent(isMine = false).copy(
            messageShieldProvider = { strict -> if (strict) checks++; null },
            timelineItemDebugInfoProvider = { reads++; TimelineItemDebugInfo("", packet, null) },
        )
        val combined = inspectAssistantEvent(event, protocol)
        assertThat(combined.notice).isEqualTo(MatrixAssistantNotice.Question("fixture"))
        assertThat(combined.anchor?.summary?.title).isEqualTo("Heizung prüfen")
        assertThat(checks).isEqualTo(1)
        assertThat(reads).isEqualTo(1)
        val edited = event.copy(timelineItemDebugInfoProvider = { TimelineItemDebugInfo("", packet, packet) })
        assertThat(inspectAssistantEvent(edited, protocol).notice).isNull()
        assertThat(inspectAssistantEvent(edited, protocol).anchor).isNull()
    }
}

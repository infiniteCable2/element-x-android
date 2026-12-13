// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import com.google.common.truth.Truth.assertThat
import io.element.android.features.messages.impl.timeline.aTimelineItemEvent
import io.element.android.features.messages.impl.timeline.model.TimelineItem
import io.element.android.libraries.matrix.api.core.EventId
import io.element.android.libraries.preferences.api.store.ProgressStop
import kotlinx.collections.immutable.persistentListOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class ActivityContinuityTest {
    private val sub = "abba".repeat(8)
    private val protocol = ProgressProtocol("!room:example.org", null)
    private val data = Json.parseToJsonElement(checkNotNull(javaClass.getResource("/nova-progress.json")).readText()).jsonObject
    private val wire = data.getValue("snapshot").toString()
    private val first = checkNotNull(protocol.snapshot(wire, sub))

    private fun event(key: String) = """{"type":"m.room.message","content":${data[key]}}"""

    @Test
    fun aNewObjectiveKeepsTheStepIdentitiesAndCannotBeRevertedByAnOlderSnapshot() {
        val ledger = ProgressLedger()
        val initial = first.copy(title = "Wetter prüfen")
        val changed = first.copy(title = "Vorhersage vergleichen", revision = first.revision + 1)
        ledger.accept(initial, 0)
        ledger.accept(changed, 100)
        ledger.accept(initial, 200)
        ledger.accept(changed.copy(title = "Veraltet"), 300)
        val current = ledger.visible(700).values.single().single()
        assertThat(current.title).isEqualTo(changed.title)
        assertThat(current.steps).isEqualTo(first.steps)
        assertThat(current.durationMs).isEqualTo(first.durationMs)
    }

    @Test
    fun `only a live packet can offer stop`() {
        val history = checkNotNull(protocol.summary(event("comment")))
        assertThat(history.id).isEqualTo(first.id)
        assertThat(history.steps.map { it.tool }).containsExactly("web_search", "web_fetch").inOrder()
        assertThat(history.cancellable).isFalse()
        assertThat(first.cancellable).isTrue()
        assertThat(first.subscription).isEqualTo(sub)
        assertThat(protocol.snapshot(wire.replace("\"v\":1", "\"v\":4"), sub)).isNull()
        assertThat(protocol.snapshot(wire, "0".repeat(32))).isNull()
        assertThat(protocol.summary(event("answer").replace("web_fetch", "bad tool"))).isNull()
        assertThat(protocol.summary(event("answer").replace("\"v\":1", "\"v\":1,\"cancellable\":true"))).isNull()
        assertThat(protocol.snapshot(wire.replace("web_fetch", "bad\\u202e"), sub)).isNull()
        assertThat(protocol.snapshot(wire.replace("\"tool\":", "\"bogus\":{} ,\"tool\":"), sub)).isNull()
        assertThat(protocol.snapshot(wire.replace("\"cancellable\":true", "\"cancellable\":\"true\""), sub)).isNull()
    }

    @Test
    fun `same tool in parallel has two stable steps while delivery and waiting do not inflate count`() {
        val second = first.steps.last()
        val calls = listOf(second.copy(id = "s1"), second, second.copy(id = "s3", kind = WorkKind.DELIVERY),
            second.copy(id = "s4", kind = WorkKind.MODEL, state = WorkState.WAITING))
        val phase = first.copy(steps = calls)
        assertThat(phase.parallel).isEqualTo(2)
        assertThat(phase.copy(steps = calls.drop(1)).parallel).isEqualTo(1)
        val store = ProgressLedger()
        store.accept(phase, 0)
        val done = calls.map { it.copy(state = WorkState.COMPLETED) }
        store.accept(phase.copy(revision = 8, steps = done), 100)
        store.accept(phase, 500)
        val visible = store.visible(800).values.single().single()
        assertThat(visible.steps).containsExactlyElementsIn(done).inOrder()
        assertThat(visible.parallel).isEqualTo(0)
    }

    @Test
    fun `bounded history with exact omission count and explicit uncertain outcomes`() {
        val base = data.getValue("snapshot").jsonObject
        val step = base.getValue("steps").jsonArray.first().jsonObject
        fun packet(count: Int) = JsonObject(base + mapOf(
            "omitted_count" to JsonPrimitive(9),
            "steps" to JsonArray(List(count) {
                JsonObject(step + mapOf("id" to JsonPrimitive("s" + (it + 1)), "state" to JsonPrimitive(if (it == 0) "blocked" else "unknown")))
            }),
        )).toString()
        val large = checkNotNull(protocol.snapshot(packet(64), sub))
        assertThat(large.steps).hasSize(64)
        assertThat(large.omitted).isEqualTo(9)
        assertThat(large.steps[0].state).isEqualTo(WorkState.BLOCKED)
        assertThat(large.steps[1].state).isEqualTo(WorkState.UNKNOWN)
        assertThat(protocol.snapshot(packet(65), sub)).isNull()
        assertThat(protocol.snapshot(packet(2).replace("\"s2\"", "\"s1\""), sub)).isNull()
    }

    @Test
    fun `cancel acknowledgement is scoped to room thread subscription and precise turn`() {
        val raw = data.getValue("cancel_result").toString()
        val ack = checkNotNull(protocol.stopResult(raw, sub))
        val stop = ProgressStop(sub, first.id.request, first.id.turn, null, "c".repeat(32))
        assertThat(ack.status).isEqualTo(StopStatus.REQUESTED)
        assertThat(ack.matches(stop, sub)).isTrue()
        assertThat(ack.copy(turn = "0".repeat(32)).matches(stop, sub)).isFalse()
        assertThat(ack.copy(request = "\$other").matches(stop, sub)).isFalse()
        assertThat(ack.copy(id = "f".repeat(32)).matches(stop, sub)).isFalse()
        assertThat(ack.matches(stop, "a".repeat(32))).isFalse()
        assertThat(protocol.stopResult(raw, "0".repeat(32))).isNull()
        assertThat(protocol.stopResult(raw.replace("requested", "success"), sub)).isNull()
        assertThat(protocol.stopResult(raw.replace("!room", "!other"), sub)).isNull()
        assertThat(protocol.stopResult(raw.replace("cancel_id", "session_id"), sub)).isNull()
        assertThat(ProgressProtocol("!room:example.org", "\$thread").stopResult(raw, sub)).isNull()
        val other = first.copy(id = first.id.copy(turn = "0".repeat(32)))
        val store = ProgressLedger()
        store.accept(first, 0)
        store.accept(other, 595)
        assertThat(store.active(610)).hasSize(2)
        assertThat(store.visible(610).values.single()).hasSize(1)
        store.finish(other.id.request, other.id.turn, true)
        assertThat(store.active(650).single()).isEqualTo(first)
        store.finish(first.id.request, other.id.turn, false)
        assertThat(store.visible(700).values.single().last().state).isEqualTo(WorkState.CANCELLED)
        store.disconnect()
        assertThat(store.active(750)).isEmpty()
    }

    @Test
    fun `history replaces live at a stable independent key and preserves SDK coordinates`() {
        val request = aTimelineItemEvent(eventId = EventId(first.id.request), isMine = true)
        val comment = aTimelineItemEvent(eventId = EventId("\$comment"), isMine = false)
        val live = mapOf(first.anchor to listOf(first))
        val before = projectActivity(persistentListOf(request), emptyMap(), live)
        assertThat(before.items[0]).isInstanceOf(TimelineItem.Virtual::class.java)
        assertThat(before.rawIndex(1)).isEqualTo(0)
        assertThat(before.displayIndex(0)).isEqualTo(1)
        val history = mapOf("\$comment" to HistoryEntry(comment, protocol.anchor(event("comment"))))
        val items = persistentListOf<TimelineItem>(comment, request)
        val after = projectActivity(items, history, live)
        assertThat(after.items).hasSize(3)
        assertThat(after.items[1].identifier()).isEqualTo(before.items[0].identifier())
        assertThat(after.rawIndex(2)).isEqualTo(1)
        assertThat(after.displayIndex(1)).isEqualTo(2)
        val next = checkNotNull(protocol.snapshot(data.getValue("next").toString(), sub))
        val continued = projectActivity(items, history, mapOf(next.anchor to listOf(next)))
        assertThat(continued.items).hasSize(4)
        assertThat(continued.displayIndex(0)).isEqualTo(1)
        assertThat(continued.rawIndex(3)).isEqualTo(1)
        val edited = projectActivity(persistentListOf(comment.copy(), request), history, emptyMap())
        assertThat(edited.items).hasSize(2)
    }

    @Test
    fun `command excerpts cannot travel with the timeline`() {
        val raw = wire.replace("\"web_fetch\"", "\"exec\",\"language\":\"shell\",\"detail\":\"git status\"")
        assertThat(protocol.snapshot(raw, sub)).isNull()
    }

    @Test
    fun `a newer verified outcome refines an unknown receipt but cannot revive a row`() {
        val store = ProgressLedger()
        val receipt = checkNotNull(protocol.summary(event("answer")))
        val missing = receipt.copy(steps = receipt.steps.map { it.copy(state = WorkState.UNKNOWN) })
        store.delivered(receipt.id)
        store.accept(receipt.copy(subscription = sub, revision = 7), 100)
        assertThat(store.refine(missing)).isEqualTo(receipt)
        assertThat(store.refine(missing.copy(revision = 8)).steps.single().state).isEqualTo(WorkState.UNKNOWN)
        assertThat(store.visible(800)).isEmpty()
    }

    @Test
    fun `a newer receipt supersedes earlier live phases in either delivery order`() {
        val store = ProgressLedger()
        store.accept(first, 0)
        val next = checkNotNull(protocol.snapshot(data.getValue("next").toString(), sub))
        store.delivered(next.id)
        store.delivered(first.id)
        store.accept(first, 1200)
        assertThat(store.visible(1500)).isEmpty()
        assertThat(store.active(1500)).isEmpty()
    }

    @Test
    fun `concurrent runs keep stable order across updates and confirmed stop does not invent a duration`() {
        val store = ProgressLedger()
        val second = first.copy(id = first.id.copy(turn = "0".repeat(32)))
        store.accept(first, 0)
        store.accept(second, 50)
        store.accept(first.copy(revision = 8), 70)
        store.finish(second.id.request, second.id.turn, cancelled = true)
        val rows = store.visible(1000).values.single()
        assertThat(rows.map { it.id }).containsExactly(first.id, second.id).inOrder()
        assertThat(rows.last().durationMs).isNull()
    }
}

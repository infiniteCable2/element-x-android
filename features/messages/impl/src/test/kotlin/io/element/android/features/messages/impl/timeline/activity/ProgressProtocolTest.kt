// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class ProgressProtocolTest {
    private val id = "abba".repeat(8)
    private val room = "!room:example.org"
    private val protocol = ProgressProtocol(room, null)
    private val fixture = Json.parseToJsonElement(checkNotNull(javaClass.getResource("/nova-progress.json")).readText()).jsonObject
    private val snapshot = fixture.getValue("snapshot").toString()
    private val first = checkNotNull(protocol.snapshot(snapshot, id))
    private fun event(part: String) = """{"type":"m.room.message","content":${fixture.getValue(part)}}"""

    @Test
    fun legacyMetadataCannotCreateActivityOrHideAnOrdinaryMessage() {
        assertThat(PROGRESS_KEY).isEqualTo("io.openclaw.progress")
        for (old in 1..3) {
            val text = """{"type":"m.room.message","content":{"msgtype":"m.text","body":"still here","io.openclaw.progress.v$old":{"v":$old}}}"""
            val anchor = checkNotNull(protocol.anchor(text))
            assertThat(anchor.summary).isNull()
            assertThat(protocol.summary(event("answer").replace(PROGRESS_KEY, "$PROGRESS_KEY.v$old"))).isNull()
        }
        assertThat(protocol.snapshot(snapshot.replace(""""v":1""", """"v":3"""), id)).isNull()
    }

    @Test
    fun `gateway fixture transfers a continuing step over a real comment`() {
        val comment = checkNotNull(protocol.summary(event("comment")))
        val next = checkNotNull(protocol.snapshot(fixture.getValue("next").toString(), id))
        val answer = checkNotNull(protocol.summary(event("answer")))
        assertThat(first.state).isEqualTo(WorkState.RUNNING)
        assertThat(first.steps.first().durationMs).isEqualTo(230L)
        assertThat(comment.state).isEqualTo(WorkState.SEALED)
        assertThat(first.id).isEqualTo(comment.id)
        assertThat(next.anchor).isEqualTo("\$comment")
        assertThat(next.current?.id).isEqualTo(comment.current?.id)
        assertThat(next.id).isEqualTo(answer.id)
        assertThat(answer.state).isEqualTo(WorkState.COMPLETED)
        val store = ProgressLedger()
        store.accept(first, 0)
        store.delivered(comment.id)
        store.accept(next, 1000)
        store.accept(first, 1400)
        assertThat(store.visible(1800).keys).containsExactly(next.anchor)
        store.delivered(answer.id)
        store.accept(next.copy(revision = 42), 2000)
        assertThat(store.visible(3000)).isEmpty()
    }

    @Test
    fun `snapshots cannot change subscription room thread or expose raw contents`() {
        assertThat(protocol.snapshot(snapshot, "b".repeat(32))).isNull()
        assertThat(ProgressProtocol("!other:example.org", null).snapshot(snapshot, id)).isNull()
        assertThat(ProgressProtocol(room, "\$thread").snapshot(snapshot, id)).isNull()
        listOf(
            snapshot.replace("\"s2\"", "\"s1\""),
            snapshot.replace("web.search", "shell command"),
            snapshot.replace("\"rev\":4", "\"rev\":0"),
            snapshot.replace("\"phase\":1", "\"phase\":2"),
            snapshot.replace("\"v\":1", "\"v\":\"1\""),
            snapshot.replace("\"s1\"", "\"s1\",\"args\":{}"),
            snapshot.replace("\"running\"", "\"stale\""),
            snapshot.take(30),
            " ".repeat(20481) + snapshot,
        ).forEach { assertThat(protocol.snapshot(it, id)).isNull() }
    }

    @Test
    fun `summary cannot be forged from a replacement running event or envelope`() {
        val original = event("answer")
        assertThat(protocol.summary(original.replace("m.room.message", "m.room.encrypted"))).isNull()
        assertThat(protocol.summary(original.replace("\"content\":{", "\"content\":{\"m.new_content\":{},"))).isNull()
        assertThat(protocol.summary(original.replace("completed", "running"))).isNull()
        assertThat(protocol.snapshot(original, id)).isNull()
    }

    @Test
    fun `a comment without durable activity can anchor the next authenticated phase`() {
        val comment = """{"type":"m.room.message","content":{"msgtype":"m.text","body":"One moment"}}"""
        assertThat(protocol.anchor(comment)).isNotNull()
        assertThat(protocol.summary(comment)).isNull()
        assertThat(protocol.anchor(comment.replace("m.text", "m.image"))).isNull()
        assertThat(protocol.anchor(comment.replace("\"body\"", "\"$PROGRESS_KEY\""))).isNull()
        assertThat(protocol.anchor(comment.replace("m.room.message", "m.room.encrypted"))).isNull()
    }

    @Test
    fun `a delayed snapshot cannot overwrite newer work or reopen a terminal phase`() {
        val store = ProgressLedger()
        store.accept(first, 0)
        assertThat(store.visible(500)).isEmpty()
        store.accept(first.copy(revision = first.revision - 1, state = WorkState.FAILED), 1000)
        assertThat(store.visible(1200)[first.anchor]?.single()).isEqualTo(first.copy(observedAt = 0))
        assertThat(store.visible(STALE_MS)[first.anchor]?.single()?.state).isEqualTo(WorkState.STALE)
        store.accept(first, STALE_MS)
        assertThat(store.visible(STALE_MS)[first.anchor]?.single()).isEqualTo(first.copy(observedAt = 0))
        store.accept(first.copy(revision = 9, state = WorkState.CANCELLED), STALE_MS)
        store.accept(first.copy(revision = 10), STALE_MS)
        assertThat(store.visible(STALE_MS)[first.anchor]?.single()?.state).isEqualTo(WorkState.CANCELLED)
    }

    @Test
    fun `all media and waiting kinds parse and approvals are immediate`() {
        for (kind in WorkKind.entries) {
            val current = checkNotNull(protocol.snapshot(snapshot.replace("web.open", kind.wire), id))
            assertThat(current.current?.kind).isEqualTo(kind)
        }
        val store = ProgressLedger()
        store.accept(first.copy(state = WorkState.WAITING), 0)
        assertThat(store.visible(0).keys).containsExactly(first.anchor)
    }

    @Test
    fun `thread snapshots and summaries are scoped to the identical root`() {
        val nested = ProgressProtocol(room, "\$root")
        val field = "\"thread_id\":\"\$root\","
        val wire = snapshot.replaceFirst("{", "{$field")
        assertThat(protocol.snapshot(wire, id)).isNull()
        assertThat(nested.snapshot(wire, id)).isEqualTo(first)
        val summary = event("answer")
            .replace("\"$PROGRESS_KEY\":{", "\"$PROGRESS_KEY\":{$field")
            .replace("\"content\":{", "\"content\":{\"m.relates_to\":{\"rel_type\":\"m.thread\",\"event_id\":\"\$root\"},")
        assertThat(nested.summary(summary)?.state).isEqualTo(WorkState.COMPLETED)
        assertThat(protocol.summary(summary)).isNull()
        assertThat(nested.summary(summary.replace("\"event_id\":\"\$root\"", "\"event_id\":\"\$other\""))).isNull()
    }

    @Test
    fun `parallel turns use the server duration and expire independently`() {
        val store = ProgressLedger()
        val current = first.copy(durationMs = 8200L)
        val parallel = current.copy(id = current.id.copy(request = "\$parallel", turn = "c".repeat(32)))
        store.accept(current, 0)
        store.accept(parallel, 400)
        assertThat(store.nextRefresh(0)).isEqualTo(600L)
        assertThat(store.visible(599)).isEmpty()
        assertThat(store.visible(600).keys).containsExactly(first.anchor)
        assertThat(store.visible(1100)[parallel.anchor]?.single()?.durationMs).isEqualTo(8200L)
        store.accept(current.copy(durationMs = 9200L), 1000)
        assertThat(store.nextRefresh(1000)).isEqualTo(400 + STALE_MS)
        assertThat(store.visible(400 + STALE_MS)[first.anchor]?.single()?.state).isEqualTo(WorkState.RUNNING)
        assertThat(store.visible(400 + STALE_MS)[parallel.anchor]?.single()?.state).isEqualTo(WorkState.STALE)
        assertThat(store.nextRefresh(1000 + STALE_MS)).isNull()
    }

    @Test
    fun `fast answers and sealed phases leave no duplicate live row`() {
        for (terminal in listOf(WorkState.COMPLETED, WorkState.SEALED)) {
            val store = ProgressLedger()
            store.accept(first, 0)
            store.accept(first.copy(revision = 8, state = terminal), 299)
            assertThat(store.visible(700)).isEmpty()
            assertThat(store.nextRefresh(700)).isNull()
        }
    }

    @Test
    fun `a structured exit code is only displayed on finished code or test steps`() {
        val gateway = checkNotNull(javaClass.getResource("/nova-progress-exit.json")).readText()
        val phase = checkNotNull(protocol.snapshot(gateway, id))
        assertThat(phase.durationMs).isEqualTo(2300L)
        assertThat(phase.steps.map { it.exitCode }).containsExactly(1, 0).inOrder()
        val wire = snapshot.replaceFirst("\"web.search\"", "\"code\",\"exit_code\":0")
        assertThat(protocol.snapshot(wire, id)?.steps?.first()?.exitCode).isEqualTo(0)
        assertThat(protocol.snapshot(wire.replace("\"code\"", "\"stt\""), id)).isNull()
        assertThat(protocol.snapshot(wire.replace("completed", "running"), id)).isNull()
        assertThat(protocol.snapshot(wire.replace("\"exit_code\":0", "\"exit_code\":4294967296"), id)).isNull()
    }
}

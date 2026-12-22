// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.assistant.api.JobStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test

class WorkWindowTest {
    private val store = WorkWindow("!room:test")
    private val lease = "1".repeat(32)
    private var request = newQuery()
    private val view get() = store.state.value
    private fun newQuery() = Json.parseToJsonElement(store.request(lease)).jsonObject
    private fun job(id: Char, state: String = "running", parent: Char? = null) = buildJsonObject {
        put("id", id.toString().repeat(32))
        put("source", "matrix")
        put("request_event_id", "\$$id")
        put("state", state)
        parent?.let { put("parent_id", it.toString().repeat(32)) }
    }

    private fun frame(
        rev: Int = 1,
        jobs: List<JsonObject> = listOf(job('a')),
        complete: Boolean = true,
        generation: Char = 'a',
    ) = buildJsonObject {
        request.forEach { (key, value) -> put(key, value) }
        put("kind", if (rev == 1) "work_snapshot" else "work_change")
        put("rev", rev)
        put("generation", generation.toString().repeat(32))
        put("complete", complete)
        put("items", JsonArray(jobs))
    }

    @Test
    fun changesBeforeSnapshotAreAppliedOnce() {
        assertThat(request.size).isEqualTo(5)
        store.receive(frame(2, listOf(job('a'), job('b', "joined", 'a'))))
        assertThat(view.available).isFalse()
        store.receive(frame())
        store.receive(frame())
        assertThat(view.inChat(null).map { it.status }).containsExactly(JobStatus.RUNNING, JobStatus.JOINED).inOrder()
        assertThat(view.inChat("\$thread")).isEmpty()
        assertThat(view.jobs.count { it.active }).isEqualTo(1)
    }

    @Test
    fun gapAndGenerationChangeRequireFreshQuery() {
        store.receive(frame())
        assertThat(store.receive(frame(3))).isTrue()
        assertThat(view.fresh).isFalse()
        val previous = frame()
        request = newQuery()
        store.receive(previous)
        assertThat(view.fresh).isFalse()
        store.receive(frame())
        assertThat(store.receive(frame(2, generation = 'b'))).isTrue()
        request = newQuery()
        store.receive(frame(1, emptyList(), false, 'b'))
        assertThat(view.jobs).isEmpty()
    }

    @Test
    fun boundedWindowKeepsMissingChildrenUnconfirmed() {
        store.receive(frame(1, listOf(job('a', "completed"), job('b', parent = 'a'))))
        assertThat(view.jobs.single { it.active }.parent).isEqualTo("a".repeat(32))
        store.receive(frame(2, listOf(job('c', "scheduled")), false))
        assertThat(view.jobs).hasSize(3)
        assertThat(view.jobs.none { it.active }).isTrue()
        assertThat(view.complete).isFalse()
        store.receive(frame(3, emptyList()))
        assertThat(view.jobs).isEmpty()
    }

    @Test
    fun rejectsForeignMalformedAndOversizedFrames() {
        for (field in listOf("room_id", "subscription_id", "query_id", "generation", "extra", "complete", "rev")) {
            store.receive(JsonObject(frame() + (field to JsonPrimitive("bad"))))
        }
        store.receive(frame(1, List(25) { job('a') }))
        store.receive(frame(1, listOf(job('a'), job('a'))))
        store.receive(frame(1, listOf(job('a', "joined"))))
        store.receive(frame(1, listOf(JsonObject(job('b') + ("title" to JsonPrimitive("secret\nline"))))))
        assertThat(view.available).isFalse()
    }

    @Test
    fun expiredDisconnectedAndRevokedViewsAreNeverCurrent() {
        store.receive(frame())
        request = newQuery()
        store.expire(lease)
        store.receive(frame())
        assertThat(view.fresh).isFalse()
        request = newQuery()
        store.receive(frame())
        store.disconnect()
        assertThat(view.jobs.single().confirmed).isFalse()
        store.revoke()
        assertThat(view.jobs).isEmpty()
    }
}

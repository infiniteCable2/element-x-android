// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.JobStatus
import io.element.android.features.assistant.api.PersonalJob
import io.element.android.features.assistant.api.WorkSource
import io.element.android.features.assistant.api.WorkView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/** One bounded, memory-only window per verified account, room and peer. */
class WorkWindow(private val room: String) {
    private val current = MutableStateFlow(WorkView())
    val state = current.asStateFlow()
    private var query: String? = null
    private var subscription: String? = null
    private var revision = 0L
    private val pending = sortedMapOf<Long, Frame>()

    @Synchronized
    fun request(lease: String): String {
        if (lease != subscription) disconnect()
        subscription = lease
        pending.clear()
        revision = 0
        query = UUID.randomUUID().toString().replace("-", "")
        return buildJsonObject {
            put("v", 1)
            put("kind", "work_list")
            put("room_id", room)
            put("subscription_id", lease)
            put("query_id", query)
        }.toString()
    }

    @Synchronized
    fun disconnect() {
        query = null
        pending.clear()
        current.value = current.value.disconnected()
    }

    @Synchronized
    fun revoke() {
        disconnect()
        current.value = WorkView()
    }

    @Synchronized
    fun expire(lease: String) {
        if (subscription == lease && revision == 0L) disconnect()
    }

    /** True requests one new snapshot. Never apply a partial sequence across a gap. */
    @Synchronized
    fun receive(obj: JsonObject): Boolean {
        if (query == null || obj.text("query_id") != query || obj.text("subscription_id") != subscription ||
            obj.text("room_id") != room || obj["v"] != JsonPrimitive(1)
        ) return false
        val frame = try {
            decode(obj)
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (revision == 0L && frame.change) {
            if (pending.size >= 8) return resync()
            pending.putIfAbsent(frame.rev, frame)
            return false
        }
        if (revision == 0L) {
            val first = current.value
            var result = frame.applyTo(if (frame.generation == first.generation) first else WorkView())
            revision = frame.rev
            for (update in pending.values) {
                if (update.generation != frame.generation) return resync()
                if (update.rev <= revision) continue
                if (update.rev != revision + 1) return resync()
                result = update.applyTo(result)
                revision = update.rev
            }
            pending.clear()
            current.value = result
            return false
        }
        if (frame.generation != current.value.generation) return resync()
        if (frame.rev <= revision) return false
        if (!frame.change || frame.rev != revision + 1) return resync()
        revision = frame.rev
        current.value = frame.applyTo(current.value)
        return false
    }

    private fun resync(): Boolean {
        disconnect()
        return true
    }

    private data class Frame(
        val generation: String, val rev: Long, val change: Boolean, val complete: Boolean, val jobs: List<PersonalJob>,
    )

    private fun Frame.applyTo(old: WorkView): WorkView {
        val retained = if (complete) emptyList() else {
            val ids = jobs.mapTo(mutableSetOf()) { it.id }
            old.jobs.filter { it.id !in ids && it.status != JobStatus.JOINED }.take(24).map { it.copy(confirmed = false) }
        }
        return WorkView(true, true, complete, jobs + retained, generation, subscription)
    }

    private fun decode(obj: JsonObject): Frame {
        require(obj.keys == FIELDS)
        val items = requireNotNull(obj["items"] as? JsonArray)
        require(items.size <= 24)
        val jobs = items.map { job(requireNotNull(it as? JsonObject)) }
        require(jobs.distinctBy { it.id }.size == jobs.size)
        val kind = obj.text("kind")
        require(kind == "work_snapshot" || kind == "work_change")
        return Frame(
            obj.token("generation"), requireNotNull(obj.time("rev")), kind == "work_change",
            requireNotNull((obj["complete"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull), jobs,
        )
    }

    private fun job(obj: JsonObject): PersonalJob {
        require(ITEM.containsAll(obj.keys))
        val id = obj.token("id")
        val parent = if ("parent_id" in obj) obj.token("parent_id") else null
        val source = requireNotNull(WorkSource.entries.find { it.name.lowercase() == obj.text("source") })
        val state = requireNotNull(JobStatus.entries.find { it.name.lowercase() == obj.text("state") })
        require(parent != id && (state != JobStatus.JOINED || parent != null && source == WorkSource.MATRIX))
        val title = if ("title" in obj) requireNotNull(obj.text("title")).also {
            require(it.isNotBlank() && it.length <= 200 && !unsafe.containsMatchIn(it))
        } else null
        return PersonalJob(
            id, source, state, parent, obj.event("request_event_id"), obj.event("thread_id"), title,
            obj.time("started_ms"), obj.time("updated_ms"), obj.time("next_ms"),
        )
    }

    private fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.token(name: String) = requireNotNull(text(name)?.takeIf(tokenPattern::matches))
    private fun JsonObject.time(name: String): Long? {
        if (name !in this) return null
        return requireNotNull((get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 })
    }

    private fun JsonObject.event(name: String): String? {
        if (name !in this) return null
        return requireNotNull(text(name)?.takeIf {
            it.length in 2..255 && it.startsWith('$') && it.none(Char::isWhitespace) && !unsafe.containsMatchIn(it)
        })
    }

    private companion object {
        val tokenPattern = Regex("[0-9a-f]{32}")
        val unsafe = Regex("""[\p{Cc}\p{Zl}\p{Zp}\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]""")
        val FIELDS = setOf("v", "kind", "room_id", "subscription_id", "query_id", "generation", "rev", "complete", "items")
        val ITEM = setOf("id", "source", "state", "parent_id", "request_event_id", "thread_id", "started_ms", "updated_ms", "next_ms", "title")
    }
}

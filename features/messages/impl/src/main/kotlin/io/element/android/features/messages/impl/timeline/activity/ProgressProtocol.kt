// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

internal const val PROGRESS_KEY = "io.openclaw.progress.v1"
internal const val STALE_MS = 75_000L

internal enum class WorkState {
    RUNNING, WAITING, COMPLETED, SEALED, FAILED, CANCELLED, REJECTED, STALE;

    val terminal get() = this != RUNNING && this != WAITING && this != STALE
}

internal enum class WorkKind(val wire: String) {
    QUEUE("queue"), WORK("work"), TOOL("tool"), SEARCH("web.search"), OPEN("web.open"), COMPARE("web.compare"),
    CODE("code"), TEST("test"), MODEL("model.wait"), RETRY("retry"), APPROVAL("approval"), QUESTION("question"),
    STT("stt"), TTS("tts"), RENDER("render"), DELIVERY("delivery")
}

internal data class WorkStep(val id: String, val kind: WorkKind, val state: WorkState, val durationMs: Long?, val exitCode: Int? = null)
internal data class PhaseId(val request: String, val turn: String, val phase: Long)
internal data class ProgressPhase(
    val id: PhaseId,
    val after: String?,
    val revision: Long,
    val state: WorkState,
    val steps: List<WorkStep>,
    val durationMs: Long? = null,
    val observedAt: Long? = null,
) {
    val anchor get() = after ?: id.request
    val current get() = steps.lastOrNull { it.state == WorkState.WAITING } ?: steps.lastOrNull { it.state == WorkState.RUNNING }
}

internal class ProgressProtocol(private val room: String, private val thread: String?) {
    fun snapshot(json: String, subscription: String): ProgressPhase? {
        if (json.length > 12_288 || !token.matches(subscription)) return null
        return decode(parse(json) ?: return null, subscription)
    }

    // A real comment can be delivered before the first durable step (e.g. transient model wait).
    // It may anchor a verified live continuation even though it has no history to display.
    class Anchor(val summary: ProgressPhase?)

    fun summary(json: String): ProgressPhase? = anchor(json)?.summary

    fun anchor(json: String): Anchor? {
        if (json.length > 131_072) return null
        val root = parse(json) ?: return null
        if (root.string("type") != "m.room.message") return null
        val content = root["content"] as? JsonObject ?: return null
        val relation = content["m.relates_to"] as? JsonObject
        if (relation?.string("rel_type") == "m.replace" || "m.new_content" in content) return null
        if (thread != null && (relation?.string("rel_type") != "m.thread" || relation.string("event_id") != thread)) return null
        if (thread == null && relation?.string("rel_type") == "m.thread") return null
        if (PROGRESS_KEY !in content) {
            return if (content.string("msgtype") == "m.text" || content.string("msgtype") == "m.notice") Anchor(null) else null
        }
        return decode(content[PROGRESS_KEY] as? JsonObject ?: return null, null)?.let(::Anchor)
    }

    private fun decode(obj: JsonObject, subscription: String?): ProgressPhase? {
        if (obj.keys.any { it !in keys } || obj["v"] != JsonPrimitive(1)) return null
        if (obj.string("room_id") != room || obj["thread_id"] != thread?.let(::JsonPrimitive)) return null
        if (subscription == null) {
            if (obj.string("kind") != "summary" || "subscription_id" in obj) return null
        } else if (obj.string("kind") != "snapshot" || obj.string("subscription_id") != subscription) return null
        val request = obj.event("request_event_id") ?: return null
        val turn = obj.string("turn_id")?.takeIf(token::matches) ?: return null
        val phase = obj.number("phase")?.takeIf { it in 1..Int.MAX_VALUE } ?: return null
        val revision = obj.number("rev")?.takeIf { it in 1..Int.MAX_VALUE } ?: return null
        val after = if ("after_event_id" in obj) obj.event("after_event_id") ?: return null else null
        if ((phase > 1) != (after != null) || after == request) return null
        val state = obj.state() ?: return null
        if (subscription == null && !state.terminal) return null
        val items = obj["steps"] as? JsonArray ?: return null
        if (items.size > 24) return null
        val ids = mutableSetOf<String>()
        val steps = items.map {
            val step = it as? JsonObject ?: return null
            if (step.keys.any { name -> name !in stepKeys }) return null
            val id = step.string("id")?.takeIf(stepId::matches) ?: return null
            if (!ids.add(id)) return null
            val kind = WorkKind.entries.find { candidate -> candidate.wire == step.string("kind") } ?: return null
            val status = step.state()?.takeUnless { value -> value == WorkState.SEALED } ?: return null
            val ms = if ("duration_ms" in step) step.number("duration_ms")?.takeIf { value -> value in 0..604_800_000L } ?: return null else null
            val exit = if ("exit_code" in step) {
                if ((kind != WorkKind.CODE && kind != WorkKind.TEST) || (status != WorkState.COMPLETED && status != WorkState.FAILED)) return null
                step.number("exit_code")?.takeIf { value -> value in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt() ?: return null
            } else null
            WorkStep(id, kind, status, ms, exit)
        }
        val duration = if ("duration_ms" in obj) obj.number("duration_ms")?.takeIf { it in 0..604_800_000L } ?: return null else null
        return ProgressPhase(PhaseId(request, turn, phase), after, revision, state, steps, duration)
    }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
    private fun JsonObject.event(key: String) = string(key)?.takeIf { it.length in 2..255 && it.startsWith('$') && it.none(Char::isWhitespace) }
    private fun JsonObject.state() = WorkState.entries.find { it != WorkState.STALE && it.name.lowercase() == string("state") }

    private fun parse(json: String): JsonObject? = try {
        Json.parseToJsonElement(json) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        val token = Regex("[a-f0-9]{32}")
        val stepId = Regex("s[1-9][0-9]{0,9}")
        val stepKeys = setOf("id", "kind", "state", "duration_ms", "exit_code")
        val keys = setOf(
            "v", "kind", "room_id", "subscription_id", "thread_id", "request_event_id", "after_event_id", "phase", "turn_id", "rev", "state", "steps",
            "duration_ms",
        )
    }
}

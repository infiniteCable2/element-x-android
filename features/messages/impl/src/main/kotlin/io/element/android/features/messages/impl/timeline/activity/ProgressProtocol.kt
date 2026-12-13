// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import io.element.android.libraries.preferences.api.store.AssistantProgressWire
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

internal const val PROGRESS_KEY = AssistantProgressWire.TYPE
internal const val STALE_MS = 75_000L

internal enum class WorkState {
    RUNNING, WAITING, COMPLETED, SEALED, FAILED, CANCELLED, REJECTED, STALE, UNKNOWN, BLOCKED;

    val terminal get() = this != RUNNING && this != WAITING && this != STALE
}

internal enum class WorkKind(val wire: String) {
    QUEUE("queue"), WORK("work"), TOOL("tool"), SEARCH("web.search"), OPEN("web.open"), COMPARE("web.compare"),
    CODE("code"), TEST("test"), MODEL("model.wait"), RETRY("retry"), APPROVAL("approval"), QUESTION("question"),
    STT("stt"), TTS("tts"), RENDER("render"), DELIVERY("delivery")
}

internal enum class WorkError { TIMEOUT, DENIED, UNAVAILABLE, INVALID_INPUT, FAILED }

internal data class ParameterLabel(val en: String, val de: String, val unit: String?)

internal data class WorkStep(
    val id: String,
    val kind: WorkKind,
    val state: WorkState,
    val durationMs: Long?,
    val exitCode: Int? = null,
    val tool: String? = null,
    val action: String? = null,
    val actionDe: String? = null,
    val labels: Map<String, ParameterLabel> = emptyMap(),
    val hasDetails: Boolean = false,
    val parameters: Map<String, JsonPrimitive> = emptyMap(),
    val error: WorkError? = null,
    val redacted: Boolean = false,
) {
    val operation get() = kind in operations

    private companion object {
        val operations = setOf(WorkKind.TOOL, WorkKind.CODE, WorkKind.TEST, WorkKind.SEARCH, WorkKind.OPEN, WorkKind.COMPARE)
    }
}

internal enum class StopStatus { REQUESTED, CANCELLED, FINISHED, DENIED, UNAVAILABLE }
internal data class StopResult(val request: String, val turn: String, val id: String, val status: StopStatus)

internal data class PhaseId(val request: String, val turn: String, val phase: Long)
internal data class ProgressPhase(
    val id: PhaseId,
    val after: String?,
    val revision: Long,
    val state: WorkState,
    val steps: List<WorkStep>,
    val durationMs: Long? = null,
    val observedAt: Long? = null,
    val omitted: Int = 0,
    val cancellable: Boolean = false,
    val subscription: String? = null,
    val title: String? = null,
) {
    val active get() = state == WorkState.RUNNING || state == WorkState.WAITING
    val parallel get() = steps.count { it.operation && it.state == WorkState.RUNNING }
    val anchor get() = after ?: id.request
    val current get() = steps.lastOrNull { it.state == WorkState.WAITING }
        ?: steps.lastOrNull { it.operation && it.state == WorkState.RUNNING }
        ?: steps.lastOrNull { it.state == WorkState.RUNNING }
}

internal class ProgressProtocol(private val room: String, private val thread: String?) {
    fun snapshot(json: String, subscription: String): ProgressPhase? {
        if (json.length > MAX_BYTES || !token.matches(subscription)) return null
        val obj = parse(json) ?: return null
        if (json.toByteArray().size > MAX_BYTES) return null
        return decode(obj, subscription)
    }

    fun stopResult(json: String, subscription: String): StopResult? {
        if (json.length > 4096 || !token.matches(subscription)) return null
        val obj = parse(json) ?: return null
        if (obj.keys.any { it !in resultKeys } || obj["v"] != JsonPrimitive(AssistantProgressWire.VERSION) || obj.string("kind") != "cancel_result") return null
        if (obj.string("room_id") != room || obj["thread_id"] != thread?.let(::JsonPrimitive) ||
            obj.string("subscription_id") != subscription
        ) return null
        return StopResult(
            obj.event("request_event_id") ?: return null,
            obj.string("turn_id")?.takeIf(token::matches) ?: return null,
            obj.string("cancel_id")?.takeIf(token::matches) ?: return null,
            StopStatus.entries.firstOrNull { it.name.lowercase() == obj.string("status") } ?: return null,
        )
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
        if (PROGRESS_KEY in content) {
            val obj = content[PROGRESS_KEY] as? JsonObject ?: return null
            if (obj.toString().toByteArray().size > MAX_BYTES) return null
            return decode(obj, null)?.let(::Anchor)
        }
        return if (content.string("msgtype") == "m.text" || content.string("msgtype") == "m.notice") Anchor(null) else null
    }

    private fun decode(obj: JsonObject, subscription: String?): ProgressPhase? {
        if (obj["v"] != JsonPrimitive(AssistantProgressWire.VERSION) || obj.keys.any { it !in keys }) return null
        val title = if ("title" in obj) obj.label("title", 200) ?: return null else null
        if ("cancellable" in obj && (subscription == null || obj["cancellable"] !in bools)) return null
        val omitted = if ("omitted_count" in obj) obj.number("omitted_count")?.takeIf { it in 0..1_000_000 }?.toInt() ?: return null else 0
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
        val state = obj.state()?.takeUnless { it in extraStates } ?: return null
        if (subscription == null && !state.terminal) return null
        val items = obj["steps"] as? JsonArray ?: return null
        if (items.size > 64) return null
        val ids = mutableSetOf<String>()
        val steps = items.map {
            val step = it as? JsonObject ?: return null
            if (step.keys.any { name -> name !in stepKeys && name !in detailKeys && name !in contextKeys }) return null
            val id = step.string("id")?.takeIf(stepId::matches) ?: return null
            if (!ids.add(id)) return null
            val kind = WorkKind.entries.find { candidate -> candidate.wire == step.string("kind") } ?: return null
            val status = step.state()?.takeUnless { value -> value == WorkState.SEALED } ?: return null
            val ms = if ("duration_ms" in step) step.number("duration_ms")?.takeIf { value -> value in 0..604_800_000L } ?: return null else null
            val exit = if ("exit_code" in step) {
                if ((kind != WorkKind.CODE && kind != WorkKind.TEST) || (status != WorkState.COMPLETED && status != WorkState.FAILED)) return null
                step.number("exit_code")?.takeIf { value -> value in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt() ?: return null
            } else null
            for ((key, limit) in detailKeys) {
                if (key !in step) continue
                val value = step.string(key) ?: return null
                if (value.isBlank() || value.length > limit || invisible.containsMatchIn(value)) return null
                if (key == "tool" && !technical.matches(value)) return null
            }
            val tool = step.string("tool")
            if ("has_details" in step && step["has_details"] != JsonPrimitive(true)) return null
            if ("redacted" in step && step["redacted"] != JsonPrimitive(true)) return null
            val error = if ("error_kind" in step) {
                if (status !in failureStates) return null
                WorkError.entries.firstOrNull { it.name.lowercase() == step.string("error_kind") } ?: return null
            } else null
            val parameters = if ("params" in step) {
                decodeParameters(step["params"] as? JsonObject ?: return null) ?: return null
            } else emptyMap()
            val labels = if ("params_labels" in step) {
                val fields = step["params_labels"] as? JsonObject ?: return null
                fields.mapValues { (key, data) ->
                    if (key !in parameters || data !is JsonObject || data.keys.any { it !in labelKeys }) return null
                    ParameterLabel(
                        data.label("en", 48) ?: return null,
                        data.label("de", 48) ?: return null,
                        if ("unit" in data) data.label("unit", 12) ?: return null else null,
                    )
                }
            } else emptyMap()
            WorkStep(
                id, kind, status, ms, exit, tool, step.string("action"), step.string("action_de"),
                labels, "has_details" in step, parameters, error, redacted = "redacted" in step,
            )
        }
        val duration = if ("duration_ms" in obj) obj.number("duration_ms")?.takeIf { it in 0..604_800_000L } ?: return null else null
        return ProgressPhase(
            PhaseId(request, turn, phase), after, revision, state, steps, duration,
            omitted = omitted, cancellable = !state.terminal && obj["cancellable"] == JsonPrimitive(true),
            subscription = subscription, title = title,
        )
    }

    private fun decodeParameters(values: JsonObject): Map<String, JsonPrimitive>? {
        if (values.size > 4) return null
        return values.mapValues { (key, value) ->
            if (!parameterKey.matches(key) || value !is JsonPrimitive || value.isString) return null
            if (value !in bools) {
                val number = value.content.takeIf { it.length <= 32 && numeric.matches(it) }?.toBigDecimalOrNull() ?: return null
                if (number.abs() > maxParameter) return null
            }
            value
        }
    }

    private fun JsonObject.label(key: String, limit: Int) = string(key)?.takeIf {
        it.isNotBlank() && it.length <= limit && !invisible.containsMatchIn(it)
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
        val resultKeys = setOf("v", "kind", "room_id", "subscription_id", "request_event_id", "thread_id", "turn_id", "cancel_id", "status")
        val bools = setOf(JsonPrimitive(true), JsonPrimitive(false))
        val parameterKey = Regex("[a-z][a-z0-9_]{0,31}")
        val numeric = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]{1,3})?""")
        val maxParameter = 10_000.toBigDecimal()
        val failureStates = setOf(WorkState.FAILED, WorkState.BLOCKED, WorkState.REJECTED)
        val contextKeys = setOf("params", "redacted", "error_kind", "has_details", "params_labels")
        val extraStates = setOf(WorkState.UNKNOWN, WorkState.BLOCKED)
        val technical = Regex("[a-zA-Z0-9._+:-]{1,96}")
        val invisible = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]""")
        const val MAX_BYTES = 20 * 1024
        val detailKeys = mapOf("tool" to 32, "action" to 64, "action_de" to 64)
        val labelKeys = setOf("en", "de", "unit")
        val stepKeys = setOf("id", "kind", "state", "duration_ms", "exit_code")
        val keys = setOf(
            "v", "kind", "room_id", "subscription_id", "thread_id", "request_event_id", "after_event_id", "phase", "turn_id", "rev", "state", "steps",
            "duration_ms", "title", "omitted_count", "cancellable",
        )
    }
}

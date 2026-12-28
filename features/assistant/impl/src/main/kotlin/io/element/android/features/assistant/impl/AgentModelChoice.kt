/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal const val MANAGEMENT_MODEL = "users.management.model"
private val modelReference = Regex("""[\w.+-]+/[\w.+:-]+(?:/[\w.+:-]+)*""")
private fun JsonObject.reference(field: String) = if (getValue(field) == JsonNull) null else (getValue(field) as JsonPrimitive).let {
    check(it.isString && it.content.length <= 192 && modelReference.matches(it.content))
    it.content
}

private data class ModelSelection(
    val before: String?,
    val inherited: String?,
    val canInherit: Boolean,
    val fallbackCount: Int?,
    val choices: List<String>,
    val reviewId: String,
)

// The first page carries the entire stored setting. Only editing needs all alternatives.
private suspend fun readModelSelection(link: AssistantOperatorSession, agentId: String, allChoices: Boolean): ModelSelection {
    check(MANAGEMENT_MODEL in link.methods)
    var params = buildJsonObject {
        put("operation", "read")
        put("agentId", agentId)
    }
    val choices = linkedSetOf<String>()
    val cursors = mutableSetOf<String>()
    var first: JsonObject? = null
    while (true) {
        val page = link.request(MANAGEMENT_MODEL, params) as JsonObject
        val header = JsonObject(page - "next" - "choices")
        if (first == null) first = header
        check(first == header)
        val items = page.getValue("choices") as JsonArray
        check(items.size <= 24)
        for (item in items) {
            check(choices.add(checkNotNull(JsonObject(mapOf("id" to item)).reference("id"))))
        }
        if ("next" !in page) break
        val next = page.identifier("next")
        check(items.isNotEmpty() && ENROLLMENT_REVIEW_ID.matches(next) && cursors.add(next) && cursors.size < 64)
        if (!allChoices) break
        params = buildJsonObject {
            put("operation", "more")
            put("after", next)
        }
    }
    val row = checkNotNull(first)
    check(row.keys == setOf("reviewId", "agentId", "before", "inherited", "canInherit", "fallbackCount"))
    val reviewId = row.identifier("reviewId")
    check(ENROLLMENT_REVIEW_ID.matches(reviewId) && row.identifier("agentId") == agentId)
    val before = row.reference("before")
    val inherited = row.reference("inherited")
    val canInherit = when (row.getValue("canInherit")) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false
        else -> error("Invalid inheritance flag")
    }
    check(!canInherit || (before != null && inherited != null))
    check(before == null || before !in choices)
    val count = row.getValue("fallbackCount") as JsonPrimitive
    check(!count.isString && (count == JsonNull || checkNotNull(count.intOrNull) >= 0))
    return ModelSelection(before, inherited, canInherit, count.intOrNull, choices.toList(), reviewId)
}

internal class AgentModelChoice private constructor(
    val agent: ManagementDirectory.Agent,
    val before: String?,
    val inherited: String?,
    val canInherit: Boolean,
    val fallbackCount: Int?,
    val choices: List<String>,
    private val reviewId: String,
) {
    class Selection(val ref: String?)
    val select = CompletableDeferred<Selection?>()
    val confirm = CompletableDeferred<Boolean>()
    private var requested = false
    private var plan: String? = null
    var value: String? = null
        private set
    var effect: ChangeEffect? = null
        private set

    companion object {
        suspend fun read(link: AssistantOperatorSession, agent: ManagementDirectory.Agent): AgentModelChoice {
            check(agent.origin != "external")
            val (before, inherited, canInherit, count, choices, reviewId) = readModelSelection(link, agent.id, allChoices = true)
            check((if (before != null) "agent" else "default") == agent.origin)
            check(agent.model == (before ?: inherited))
            return AgentModelChoice(agent, before, inherited, canInherit, count, choices, reviewId)
        }
    }

    suspend fun preview(link: AssistantOperatorSession, next: String?) {
        check(!requested && MANAGEMENT_MODEL in link.methods)
        check(if (next == null) canInherit else next in choices)
        requested = true
        val reply = link.request(MANAGEMENT_MODEL, buildJsonObject {
            put("operation", "preview")
            put("reviewId", reviewId)
            put("value", JsonPrimitive(next))
        }) as JsonObject
        val id = reply.identifier("planId")
        check(ENROLLMENT_REVIEW_ID.matches(id))
        val action = ChangeEffect.entries.single { it.wire == reply.identifier("effect") }
        check(reply == buildJsonObject {
            put("planId", id)
            put("agentId", agent.id)
            put("before", JsonPrimitive(before))
            put("inherited", JsonPrimitive(inherited))
            put("fallbackCount", JsonPrimitive(fallbackCount))
            put("value", JsonPrimitive(next))
            put("effect", action.wire)
        })
        plan = id
        value = next
        effect = action
    }

    suspend fun apply(link: AssistantOperatorSession) {
        val id = checkNotNull(plan)
        plan = null
        check(MANAGEMENT_MODEL in link.methods && effect != ChangeEffect.Restart && confirm.await())
        val result = link.request(MANAGEMENT_MODEL, buildJsonObject {
            put("operation", "apply")
            put("planId", id)
        })
        check(result == buildJsonObject {
            put("planId", id)
            put("outcome", "saved")
        })
    }
}

// The same model can be pinned to the agent or inherited from the gateway.
internal class AgentModelCheck(session: AssistantOperatorSession, choice: AgentModelChoice) : ManagementCheck(
    session,
    MANAGEMENT_MODEL,
    R.string.agent_model_recheck,
    R.string.agent_model_unavailable,
) {
    private data class Setting(val origin: String, val model: String?)

    private val agentId = choice.agent.id
    private val previous = Setting(choice.agent.origin, choice.agent.model)
    private val requested = choice.value?.let { Setting("agent", it) } ?: Setting("default", checkNotNull(choice.inherited))

    init {
        check(choice.effect != null && choice.effect != ChangeEffect.Restart && requested != previous)
    }

    override suspend fun compare(session: AssistantOperatorSession): Int {
        // A runtime directory may still describe the previous model during a reload.
        val current = readModelSelection(session, agentId, allChoices = false)
        val origin = if (current.before == null) "default" else "agent"
        return when (Setting(origin, current.before ?: current.inherited)) {
            previous -> R.string.agent_model_previous
            requested -> if (current.before == null) R.string.agent_model_inherited else R.string.agent_model_pinned
            else -> R.string.agent_model_other
        }
    }
}

@Composable
internal fun AgentModelFields(model: AgentModelChoice, cancel: () -> Unit) {
    Text(stringResource(R.string.agent_model_edit))
    Text(model.agent.id)
    if (model.before != null) ManagementField(R.string.directory_custom, model.before)
    ManagementField(R.string.agent_model_default, model.inherited ?: stringResource(R.string.directory_no_model))
    model.fallbackCount?.let { Text(stringResource(R.string.agent_model_fallbacks, it)) }
    Text(stringResource(R.string.agent_model_scope))
    val effect = model.effect
    if (effect == null) {
        if (model.canInherit) {
            TextButton(onClick = { model.select.complete(AgentModelChoice.Selection(null)) }) { Text(stringResource(R.string.agent_model_reset)) }
        }
        if (model.choices.isEmpty() && !model.canInherit) Text(stringResource(R.string.agent_model_none))
        var query by remember(model) { mutableStateOf("") }
        if (model.choices.size > 8) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.agent_model_search)) },
                singleLine = true,
            )
        }
        val matches = model.choices.filter { it.contains(query.trim(), ignoreCase = true) }
        if (matches.isEmpty() && query.isNotBlank()) Text(stringResource(R.string.agent_model_no_match))
        var limit by remember(model, query) { mutableStateOf(24) }
        for (ref in matches.take(limit)) {
            TextButton(onClick = { model.select.complete(AgentModelChoice.Selection(ref)) }) { Text(ref) }
        }
        if (matches.size > limit) {
            TextButton(onClick = { limit += 24 }) { Text(stringResource(R.string.agent_model_limit, matches.size - limit)) }
        }
    } else {
        if (model.value == null) Text(stringResource(R.string.agent_model_reset))
        ManagementField(R.string.agent_model_next, checkNotNull(model.value ?: model.inherited))
        Text(stringResource(effect.label))
        if (effect != ChangeEffect.Restart) {
            Button(onClick = { model.confirm.complete(true) }) { Text(stringResource(R.string.agent_model_save)) }
        }
    }
    TextButton(onClick = cancel) { Text(stringResource(R.string.screen_assistant_back)) }
}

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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val MANAGEMENT_RENAME = "users.management.rename"

internal const val MANAGEMENT_AGENT_NAME = "users.management.agentName"

internal sealed class DirectoryRename(
    val id: String,
    val previous: String?,
    private val method: String,
    private val key: String,
) {
    val approve = CompletableDeferred<Boolean>()
    var proposed: String? = null
        private set
    var effect: ChangeEffect? = null
        private set
    private var reviewId: String? = null
    private var requested = false

    abstract fun valid(value: String): Boolean
    protected abstract fun fields(): JsonObject
    protected abstract fun receipt(review: String): JsonObject
    protected open fun changeEffect(reply: JsonObject): ChangeEffect? = null

    suspend fun preview(session: AssistantOperatorSession, value: String) {
        check(method in session.methods && valid(value) && !requested)
        requested = true
        val draft = buildJsonObject {
            fields().forEach { (name, field) -> put(name, field) }
            put("previous", JsonPrimitive(previous))
            put("displayName", value)
        }
        val response = session.request(method, buildJsonObject {
            put("operation", "preview")
            draft.forEach { (name, field) -> put(name, field) }
        }) as JsonObject
        val review = response.identifier(key)
        check(ENROLLMENT_REVIEW_ID.matches(review))
        val action = changeEffect(response)
        check(response == buildJsonObject {
            draft.forEach { (name, field) -> put(name, field) }
            put(key, review)
            action?.let { put("effect", it.wire) }
        })
        effect = action
        reviewId = review
        proposed = value
    }

    suspend fun apply(session: AssistantOperatorSession) {
        val review = checkNotNull(reviewId)
        reviewId = null
        check(method in session.methods && effect != ChangeEffect.Restart && approve.await())
        val response = session.request(method, buildJsonObject {
            put("operation", "apply")
            put(key, review)
        })
        check(response == receipt(review))
    }
}

internal fun ManagementDirectory.Person.canRename() = !owner && !pending && !archived

internal class ProfileRename(private val person: ManagementDirectory.Person) :
    DirectoryRename(person.id, person.name, MANAGEMENT_RENAME, "reviewId") {
    override fun valid(value: String) = person.canRename() && value != previous && MemberDraft.validName(value)
    override fun fields() = buildJsonObject {
        put("profileId", id)
        put("updatedAt", person.updatedAt)
    }

    override fun receipt(review: String) = buildJsonObject {
        put("reviewId", review)
        put("profileId", id)
        put("displayName", checkNotNull(proposed))
    }
}

internal class AgentRename(private val agent: ManagementDirectory.Agent) :
    DirectoryRename(agent.id, agent.name, MANAGEMENT_AGENT_NAME, "planId") {
    override fun valid(value: String) = agent.origin != "external" && value != previous && validAgentName(value)

    override fun fields() = buildJsonObject { put("agentId", id) }
    override fun changeEffect(reply: JsonObject) = ChangeEffect.entries.single { it.wire == reply.identifier("effect") }
    override fun receipt(review: String) = buildJsonObject {
        put("planId", review)
        put("outcome", "saved")
    }
}

@Composable
internal fun DirectoryRenameFields(form: DirectoryRename, cancel: () -> Unit, preview: (String) -> Unit) {
    val proposal = form.proposed
    val agent = form is AgentRename
    Text(stringResource(if (agent) R.string.agent_name_edit else R.string.profile_rename))
    ManagementField(if (agent) R.string.agent_name_id else R.string.screen_management_profile, form.id)
    ManagementField(R.string.profile_name_before, form.previous ?: stringResource(R.string.directory_unnamed))
    Text(stringResource(if (agent) R.string.agent_name_scope else R.string.profile_name_scope))
    if (proposal == null) {
        var next by remember(form) { mutableStateOf(form.previous.orEmpty()) }
        OutlinedTextField(
            value = next,
            onValueChange = { next = it },
            label = { Text(stringResource(R.string.profile_name_after)) },
            singleLine = true,
        )
        Button(enabled = form.valid(next.trim()), onClick = { preview(next.trim()) }) {
            Text(stringResource(R.string.profile_name_preview))
        }
        TextButton(onClick = cancel) { Text(stringResource(R.string.screen_assistant_back)) }
    } else {
        ManagementField(R.string.profile_name_after, proposal)
        form.effect?.let { Text(stringResource(it.label)) }
        if (form.effect != ChangeEffect.Restart) {
            Button(onClick = { form.approve.complete(true) }) { Text(stringResource(R.string.profile_name_save)) }
        }
        TextButton(onClick = { form.approve.complete(false) }) { Text(stringResource(R.string.screen_assistant_back)) }
    }
}

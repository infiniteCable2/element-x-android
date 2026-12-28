/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.text.DateFormat
import java.util.Date

internal data class AgentDeletions(val sampledAtMs: Long, val entries: Map<String, State>) {
    enum class State { Pending, Template, Complete }
}

private val journalAgentId = Regex("[a-z0-9][a-z0-9_-]{0,63}")

internal suspend fun readAgentDeletions(link: AssistantOperatorSession): AgentDeletions {
    check(MANAGEMENT_IMPACT in link.methods)
    val entries = linkedMapOf<String, AgentDeletions.State>()
    val seen = mutableSetOf<String>()
    var after: String? = null
    var sampled: Long? = null
    do {
        val page = link.request(MANAGEMENT_IMPACT, buildJsonObject {
            put("view", "agentDeletions")
            after?.let { put("after", it) }
        }) as JsonObject
        check(page.keys - "next" == setOf("entries", "sampledAtMs"))
        val time = page.getValue("sampledAtMs") as JsonPrimitive
        val timestamp = checkNotNull(time.longOrNull)
        check(!time.isString && timestamp in 1..253402300799999L && (sampled == null || sampled == timestamp))
        sampled = timestamp
        val rows = page.getValue("entries") as JsonArray
        check(rows.size <= 32 && (rows.isNotEmpty() || after == null))
        for (entry in rows) {
            val row = entry as JsonObject
            check(row.keys == setOf("agentId", "state"))
            val id = row.identifier("agentId")
            check(journalAgentId.matches(id))
            val state = when (row.identifier("state")) {
                "pending" -> AgentDeletions.State.Pending
                "template" -> AgentDeletions.State.Template
                "complete" -> AgentDeletions.State.Complete
                else -> error("Invalid agent deletion state")
            }
            check(entries.put(id, state) == null)
        }
        after = if ("next" in page) page.identifier("next").also {
            check(rows.size == 32 && ENROLLMENT_REVIEW_ID.matches(it) && seen.add(it) && seen.size < 256)
        } else null
    } while (after != null)
    return AgentDeletions(checkNotNull(sampled), entries)
}

private fun AgentDeletions.State.label() = when (this) {
    AgentDeletions.State.Pending -> R.string.screen_deletions_pending
    AgentDeletions.State.Template -> R.string.screen_deletions_template
    AgentDeletions.State.Complete -> R.string.screen_deletions_complete
}

// A journal row identifies an agent, not the operation or incarnation. Show both observations independently.
internal data class RemovalSample(val sampledAtMs: Long, val journal: AgentDeletions.State?, val listed: Boolean)

internal class RemovalCheck(val agentId: String, session: AssistantOperatorSession) {
    private val operator = checkNotNull(session.operatorId)
    private val account = checkNotNull(session.channelAccountId)

    companion object {
        fun canRead(methods: Set<String>) = MANAGEMENT_DIRECTORY in methods && MANAGEMENT_IMPACT in methods
    }

    suspend fun read(session: AssistantOperatorSession): RemovalSample {
        check(operator == session.operatorId && account == session.channelAccountId)
        check(canRead(session.methods))
        val journal = readAgentDeletions(session)
        val directory = readManagementDirectory(session)
        return RemovalSample(journal.sampledAtMs, journal.entries[agentId], directory.agents.any { it.id == agentId })
    }
}

@Composable
internal fun RemovalCheckFields(agentId: String, sample: RemovalSample?, refresh: (() -> Unit)?, close: () -> Unit) {
    Text(stringResource(if (sample == null) R.string.screen_retire_unconfirmed else R.string.screen_retire_findings))
    if (sample != null) {
        Text(agentId)
        Text(stringResource(R.string.gateway_status_sample, DateFormat.getDateTimeInstance().format(Date(sample.sampledAtMs))))
        Text(stringResource(sample.journal?.label() ?: R.string.screen_retire_no_entry))
        Text(stringResource(if (sample.listed) R.string.screen_retire_listed else R.string.screen_retire_absent))
    }
    if (refresh == null) {
        Text(stringResource(R.string.management_missing_action))
    } else {
        Button(onClick = refresh) { Text(stringResource(R.string.screen_retire_read)) }
    }
    TextButton(onClick = close) { Text(stringResource(R.string.screen_retire_return)) }
}

@PreviewsDayNight
@Composable
private fun UnconfirmedRemovalPreview() {
    ElementPreview { androidx.compose.foundation.layout.Column { RemovalCheckFields("demo", null, {}, {}) } }
}

@PreviewsDayNight
@Composable
private fun CheckedRemovalPreview() {
    val result = RemovalSample(1700000000000L, AgentDeletions.State.Complete, false)
    ElementPreview { androidx.compose.foundation.layout.Column { RemovalCheckFields("demo", result, {}, {}) } }
}

@Composable
internal fun AgentDeletionFields(snapshot: AgentDeletions) {
    var visible by remember(snapshot) { mutableIntStateOf(8) }
    HorizontalDivider()
    Text(stringResource(R.string.gateway_status_sample, DateFormat.getDateTimeInstance().format(Date(snapshot.sampledAtMs))))
    if (snapshot.entries.isEmpty()) {
        Text(stringResource(R.string.screen_deletions_empty))
        return
    }
    if (snapshot.entries.values.any { it != AgentDeletions.State.Complete }) {
        Text(stringResource(R.string.screen_deletions_wait))
    }
    snapshot.entries.entries.take(visible).forEach { (id, state) ->
        ManagementField(state.label(), id)
    }
    if (visible < snapshot.entries.size) {
        TextButton(onClick = { visible += 8 }) { Text(stringResource(R.string.screen_deletions_more)) }
    }
}

@PreviewsDayNight
@Composable
private fun AgentDeletionPreview() {
    ElementPreview {
        androidx.compose.foundation.layout.Column {
            AgentDeletionFields(AgentDeletions(1700000000000L, mapOf(
                "demo" to AgentDeletions.State.Pending,
                "sample" to AgentDeletions.State.Template,
                "lab" to AgentDeletions.State.Complete,
            )))
        }
    }
}

@PreviewsDayNight
@Composable
private fun EmptyAgentDeletionPreview() {
    ElementPreview {
        androidx.compose.foundation.layout.Column {
            AgentDeletionFields(AgentDeletions(1700000000000L, emptyMap()))
        }
    }
}

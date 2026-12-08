/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class QuestionOption(val value: String, val label: String, val description: String?)

data class QuestionField(
    val id: String,
    val header: String?,
    val prompt: String,
    val options: List<QuestionOption>,
    val multiple: Boolean,
    val allowEmpty: Boolean,
    val allowText: Boolean,
    val secret: Boolean,
    val lines: Boolean,
    val requiresDashboard: Boolean,
)

data class AgentQuestion(
    val id: String,
    val message: String?,
    val agentId: String?,
    val expiresAtMillis: Long,
    val status: Status,
    val fields: List<QuestionField>,
) {
    enum class Status { Pending, Answered, Expired, Cancelled }
}

class AgentQuestions(private val session: AssistantOperatorSession) {
    suspend fun list(): List<AgentQuestion> {
        val payload = session.request("question.list", buildJsonObject {}) as JsonObject
        return (payload.getValue("questions") as JsonArray).map { decode(it as JsonObject) }
            .filter { it.status == AgentQuestion.Status.Pending }
    }

    suspend fun get(id: String): AgentQuestion {
        val payload = session.request("question.get", buildJsonObject { put("id", id) }) as JsonObject
        return decode(payload.getValue("question") as JsonObject).also { require(it.id == id) }
    }

    suspend fun answer(question: AgentQuestion, answers: Map<String, List<String>>) {
        require(question.status == AgentQuestion.Status.Pending)
        require(answers.keys == question.fields.map { it.id }.toSet())
        val encoded = buildJsonObject {
            for (field in question.fields) {
                val values = answers.getValue(field.id)
                require(!field.requiresDashboard && (values.isNotEmpty() || field.allowEmpty))
                require(field.multiple || field.lines || values.size <= 1)
                require(values.size <= 64 && values.all { it.length <= 4096 })
                require(field.allowText || values.all { value -> field.options.any { it.value == value } })
                put(field.id, JsonArray(values.map(::JsonPrimitive)))
            }
        }
        val payload = session.request("question.resolve", buildJsonObject {
            put("id", question.id)
            put("answers", buildJsonObject { put("answers", encoded) })
        }) as JsonObject
        require(payload.string("status") == "answered")
    }

    private fun decode(record: JsonObject): AgentQuestion {
        val status = AgentQuestion.Status.entries.single { it.name.lowercase() == record.string("status") }
        val fields = (record.getValue("questions") as JsonArray).map { raw ->
            val field = raw as JsonObject
            val options = (field.getValue("options") as JsonArray).map { item ->
                val option = item as JsonObject
                val label = requireNotNull(option.string("label"))
                QuestionOption(option.string("value") ?: label, label, option.string("description"))
            }
            require(options.distinctBy { it.value }.size == options.size)
            QuestionField(
                id = requireNotNull(field.string("questionId")),
                header = field.string("header"),
                prompt = requireNotNull(field.string("question")),
                options = options,
                multiple = field.flag("multiSelect"),
                allowEmpty = field.flag("allowEmpty"),
                allowText = options.isEmpty() || field.flag("isOther"),
                secret = field.flag("isSecret") || "secretStore" in field,
                lines = field.string("answerFormat") == "lines",
                requiresDashboard = "resource" in field || "secretStore" in field,
            )
        }
        require(fields.size in 1..3 && fields.distinctBy { it.id }.size == fields.size)
        return AgentQuestion(
            id = requireNotNull(record.string("id")),
            message = record.string("message"),
            agentId = record.string("agentId"),
            expiresAtMillis = requireNotNull(record.number("expiresAtMs")),
            status = status,
            fields = fields,
        )
    }

    private fun JsonObject.flag(key: String): Boolean {
        val value = this[key] ?: return false
        return requireNotNull((value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull)
    }
}

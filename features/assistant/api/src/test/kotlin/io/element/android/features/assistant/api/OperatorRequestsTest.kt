/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.api

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.timeline.item.event.ApprovalDecision
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Test

class OperatorRequestsTest {
    private val ref = ApprovalRef("a", ApprovalKind.Exec)
    private val pending = """{"id":"a","status":"pending","expiresAtMs":1234,""" +
        """"presentation":{"kind":"exec","commandText":"df -h","warningText":"Check target","allowedDecisions":["allow-once","deny"]}}"""

    @Test
    fun `get presents the canonical warning and resolve accepts the first committed decision`() = runTest {
        val reviewer = ApprovalReviewer(Session { method, params ->
            when (method) {
                "approval.get" -> """{"approval":$pending}"""
                "approval.resolve" -> {
                    assertThat(params.toString()).isEqualTo("""{"id":"a","kind":"exec","decision":"allow-once"}""")
                    """{"applied":false,"approval":{"id":"a","status":"denied","decision":"deny","presentation":{"kind":"exec"}}}"""
                }
                else -> error("Unexpected RPC")
            }
        })
        val request = reviewer.get(ref) as ApprovalReview.Pending
        assertThat(request.warning).isEqualTo("Check target")
        assertThat(reviewer.resolve(request, ApprovalDecision.AllowOnce).status).isEqualTo(ApprovalReview.Status.Denied)
    }

    @Test
    fun `a different id or owner cannot become the reviewed request`() = runTest {
        val reviewer = ApprovalReviewer(Session { _, _ -> """{"approval":$pending}""" })
        assertThat(runCatching { reviewer.get(ApprovalRef("b", ApprovalKind.Exec)) }.isFailure).isTrue()
        assertThat(runCatching { reviewer.get(ApprovalRef("a", ApprovalKind.Plugin)) }.isFailure).isTrue()
    }

    @Test
    fun `an unoffered decision emits no mutation`() = runTest {
        val methods = mutableListOf<String>()
        val reviewer = ApprovalReviewer(Session { method, _ ->
            methods.add(method)
            """{"approval":$pending}"""
        })
        val request = reviewer.get(ref) as ApprovalReview.Pending
        assertThat(runCatching { reviewer.resolve(request, ApprovalDecision.AllowAlways) }.isFailure).isTrue()
        assertThat(methods).containsExactly("approval.get")
    }

    @Test
    fun `only offered values are sent for a fixed choice`() = runTest {
        var mutations = 0
        val questions = AgentQuestions(Session { method, params ->
            when (method) {
                "question.get" -> """{"question":{"id":"q","status":"pending","expiresAtMs":1234,""" +
                    """"questions":[{"questionId":"route","question":"Route?","options":[{"label":"Fast","value":"fastest"}]}]}}"""
                "question.resolve" -> {
                    mutations++
                    assertThat(params.toString()).isEqualTo("""{"id":"q","answers":{"answers":{"route":["fastest"]}}}""")
                    """{"status":"answered","answers":{"answers":{"route":["fastest"]}}}"""
                }
                else -> error("Unexpected RPC")
            }
        })
        val question = questions.get("q")
        assertThat(runCatching { questions.answer(question, mapOf("route" to listOf("invented"))) }.isFailure).isTrue()
        questions.answer(question, mapOf("route" to listOf("fastest")))
        assertThat(mutations).isEqualTo(1)
    }

    private class Session(val reply: (String, JsonObject) -> String) : AssistantOperatorSession {
        override val methods = setOf("exec.approval.list")
        override suspend fun request(method: String, parameters: JsonObject): JsonElement = Json.parseToJsonElement(reply(method, parameters))
    }
}

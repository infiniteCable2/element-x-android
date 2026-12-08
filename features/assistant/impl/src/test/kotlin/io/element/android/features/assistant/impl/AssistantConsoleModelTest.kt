/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.assistant.api.ApprovalKind
import io.element.android.features.assistant.api.ApprovalRef
import io.element.android.features.assistant.api.ApprovalReview
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorPublicIdentity
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.timeline.item.event.ApprovalDecision
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Test

class AssistantConsoleModelTest {
    private val target = OperatorTarget(UserId("@me:test"), RoomId("!dm:test"), UserId("@bot:test"), DeviceId("G"))
    private val ref = ApprovalRef("a", ApprovalKind.Exec)

    @Test
    fun `lost resolve reply reads the first committed result without resending the decision`() = runTest {
        val calls = mutableListOf<String>()
        val pending = """{"status":"pending","expiresAtMs":4102444800000,""" +
            """"presentation":{"kind":"exec","commandText":"df -h","allowedDecisions":["allow-once","deny"]}}"""
        var snapshot = pending
        val access = Access(target) { method ->
            calls += method
            if (method == "approval.resolve") {
                snapshot = """{"status":"denied","decision":"deny","presentation":{"kind":"exec"}}"""
                error("Lost acknowledgement")
            }
            """{"approval":{"id":"a",${snapshot.drop(1)}}"""
        }
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Approval(ref), this)
        model.show()
        runCurrent()
        val shown = (model.content.value as ConsoleContent.Approval).review as ApprovalReview.Pending
        model.decide(shown, ApprovalDecision.AllowOnce)
        runCurrent()
        val final = (model.content.value as ConsoleContent.Approval).review as ApprovalReview.Closed
        assertThat(final.status).isEqualTo(ApprovalReview.Status.Denied)
        assertThat(calls).containsExactly("approval.get", "approval.get", "approval.resolve", "approval.get").inOrder()
    }

    @Test
    fun `an archived card for another Matrix device cannot open a personal operator session`() = runTest {
        val access = Access(target.copy(device = DeviceId("OTHER"))) { error("Unexpected RPC") }
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Approval(ref), this)
        model.show()
        runCurrent()
        assertThat(model.content.value).isEqualTo(ConsoleContent.MissingTarget)
    }

    private class Access(private val target: OperatorTarget, val reply: (String) -> String) : AssistantOperatorAccess {
        override suspend fun currentTarget() = target
        override suspend fun isPaired(target: OperatorTarget) = true
        override suspend fun publicIdentity(target: OperatorTarget) = OperatorPublicIdentity("fixture", "public")
        override suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean) = error("Unexpected pairing")
        override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T {
            check(target == this.target)
            return action(object : AssistantOperatorSession {
                override val methods = setOf("approval.get", "approval.resolve")
                override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(reply(method))
            })
        }
    }
}

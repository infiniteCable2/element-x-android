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
import io.element.android.features.assistant.api.GatewayReport
import io.element.android.features.assistant.api.OperatorBootstrapInvalid
import io.element.android.features.assistant.api.OperatorConfirmationRequired
import io.element.android.features.assistant.api.OperatorPublicIdentity
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.timeline.item.event.ApprovalDecision
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import io.element.android.libraries.matrix.api.core.SessionId
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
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

    @Test
    fun `owner approval resumes with the original code and discards it after success`() = runTest {
        val (model, access) = startPairing(OperatorConfirmationRequired())
        assertThat((model.content.value as ConsoleContent.Pair).step).isEqualTo(PairingStep.Waiting)
        model.show()
        runCurrent()
        assertThat((model.content.value as ConsoleContent.Pair).step).isEqualTo(PairingStep.Waiting)
        model.continuePairing()
        runCurrent()
        assertThat(access.calls).containsExactly("test-code", "test-code").inOrder()
        assertThat(model.content.value).isInstanceOf(ConsoleContent.Devices::class.java)
        model.continuePairing()
        runCurrent()
        assertThat(access.calls).hasSize(2)
    }

    @Test
    fun `a transport interruption can be resumed once without entering the code again`() = runTest {
        val (model, access) = startPairing(IllegalStateException())
        assertThat((model.content.value as ConsoleContent.Pair).step).isEqualTo(PairingStep.Unconfirmed)
        model.continuePairing()
        model.continuePairing()
        runCurrent()
        assertThat(access.calls).containsExactly("test-code", "test-code").inOrder()
        assertThat(model.content.value).isInstanceOf(ConsoleContent.Devices::class.java)
    }

    @Test
    fun `cancel after a lost reply forgets the code`() = runTest {
        val (model, access) = startPairing(IllegalStateException())
        assertThat((model.content.value as ConsoleContent.Pair).step).isEqualTo(PairingStep.Unconfirmed)
        model.cancelPairing()
        model.continuePairing()
        runCurrent()
        assertThat((model.content.value as ConsoleContent.Pair).step).isEqualTo(PairingStep.EnterCode)
        assertThat(access.calls).hasSize(1)
    }

    @Test
    fun `retention timeout and server rejection both require a new code`() = runTest {
        val (waiting, first) = startPairing(OperatorConfirmationRequired())
        advanceTimeBy(600_001)
        waiting.continuePairing()
        runCurrent()
        assertThat((waiting.content.value as ConsoleContent.Pair).step).isEqualTo(PairingStep.NewCode)
        assertThat(first.calls).hasSize(1)
        val (invalid, second) = startPairing(OperatorBootstrapInvalid())
        invalid.continuePairing()
        runCurrent()
        assertThat((invalid.content.value as ConsoleContent.Pair).step).isEqualTo(PairingStep.NewCode)
        assertThat(second.calls).hasSize(1)
    }

    @Test
    fun `a different target cannot use the pending bootstrap`() = runTest {
        val (model, access) = startPairing(OperatorConfirmationRequired())
        access.selected = target.copy(device = DeviceId("OTHER"))
        model.continuePairing()
        runCurrent()
        assertThat(model.content.value).isEqualTo(ConsoleContent.MissingTarget)
        assertThat(access.calls).hasSize(1)
    }

    @Test
    fun reportsExpireWithoutPollingAndRequireFreshAccess() = runTest {
        val calls = mutableListOf<String>()
        val access = Access(target) { method ->
            calls += method
            check(calls.size == 1) { "Access revoked" }
            """{"agents":[{"id":"atlas","name":"Atlas"}]}"""
        }
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Report(GatewayReport.Agents), this)
        model.show()
        runCurrent()
        advanceTimeBy(59_999)
        assertThat((model.content.value as ConsoleContent.Report).data.rows.single().name).isEqualTo("Atlas")
        advanceTimeBy(1)
        runCurrent()
        assertThat(model.content.value).isEqualTo(ConsoleContent.ReportExpired)
        advanceTimeBy(120_000)
        assertThat(calls).containsExactly("agents.list")
        model.show()
        runCurrent()
        assertThat(model.content.value).isEqualTo(ConsoleContent.Unavailable)
        assertThat(calls).containsExactly("agents.list", "agents.list")
    }

    @Test
    fun refreshAndNavigationRetireOnlyTheOldReportDeadline() = runTest {
        val access = Access(target) { method ->
            when (method) {
                "agents.list" -> """{"agents":[{"id":"atlas"}]}"""
                "models.list" -> """{"models":[{"id":"example"}]}"""
                else -> error("Unexpected RPC")
            }
        }
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Report(GatewayReport.Agents), this)
        model.show()
        runCurrent()
        advanceTimeBy(40_000)
        model.show()
        runCurrent()
        advanceTimeBy(30_000)
        assertThat(model.content.value).isInstanceOf(ConsoleContent.Report::class.java)
        model.show(ConsolePage.Report(GatewayReport.Models))
        runCurrent()
        advanceTimeBy(40_000)
        assertThat((model.content.value as ConsoleContent.Report).data.rows.single().name).isEqualTo("example")
        advanceTimeBy(20_000)
        runCurrent()
        assertThat(model.content.value).isEqualTo(ConsoleContent.ReportExpired)
        assertThat(model.back()).isTrue()
        runCurrent()
        assertThat((model.content.value as ConsoleContent.Report).data.rows.single().name).isEqualTo("atlas")
    }

    private fun TestScope.startPairing(firstResult: Exception): Pair<AssistantConsoleModel, PairAccess> {
        val access = PairAccess(target, firstResult)
        val model = AssistantConsoleModel(access, AssistantInbox(access), target.account, target, ConsolePage.Devices, this)
        model.show()
        runCurrent()
        model.pair("test-code")
        runCurrent()
        return model to access
    }

    private class PairAccess(var selected: OperatorTarget, val firstResult: Exception) : AssistantOperatorAccess {
        val calls = mutableListOf<String>()
        override suspend fun currentTarget(account: SessionId) = selected
        override suspend fun publicIdentity(target: OperatorTarget) = OperatorPublicIdentity("fixture", "public")
        override suspend fun isPaired(target: OperatorTarget) = calls.size > 1
        override suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean) {
            calls.add(bootstrapToken)
            if (calls.size == 1) throw firstResult
        }
        override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T =
            Access(selected) { error("Unexpected RPC") }.withSession(target, action)
    }

    internal class Access(private val target: OperatorTarget, val reply: (String) -> String) : AssistantOperatorAccess {
        override suspend fun currentTarget(account: SessionId) = target
        override suspend fun isPaired(target: OperatorTarget) = true
        override suspend fun publicIdentity(target: OperatorTarget) = OperatorPublicIdentity("fixture", "public")
        override suspend fun pair(target: OperatorTarget, bootstrapToken: String, recoverPairing: Boolean) = error("Unexpected pairing")
        override suspend fun <T> withSession(target: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T {
            check(target == this.target)
            return action(object : AssistantOperatorSession {
                override val methods = setOf("approval.get", "approval.resolve", "agents.list", "models.list")
                override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(reply(method))
            })
        }
    }
}

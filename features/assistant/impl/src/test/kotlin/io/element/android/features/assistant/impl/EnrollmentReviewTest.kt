/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Test

class EnrollmentReviewTest {
    private val id = "46e16f4a-32ed-4e31-b112-601521f1fb75"
    private val request = "46e16f4a-32ed-4e31-b112-601521f1fb76"
    private val key = "a".repeat(64)
    private val invite = """
        {"id":"$id","profileId":"member","role":null,"expiresAtMs":1234567890123,
        "identity":{"channelId":"matrix","accountId":"default","senderId":"@member:example.org"},
        "scopes":["operator.questions","operator.read"]}
    """.trimIndent()
    private val applicant = invite.dropLast(1) + ""","requestId":"$request","peerDeviceId":"phone","operatorId":"$key"}"""
    private val receipt = """{"requestId":"$request","status":"approved","approvedScopes":["operator.read"]}"""
    private val approve = EnrollmentDecision.Approve(setOf("operator.read"))

    private class Link(vararg pages: String) : AssistantOperatorSession {
        override var channelAccountId: String? = "default"
        override var operatorId: String? = "owner-device"
        override var methods = setOf("users.enrollment.list", "users.enrollment.decide", "users.enrollment.revoke")
        val sent = mutableListOf<Pair<String, JsonObject>>()
        private val responses = pages.iterator()
        override suspend fun request(method: String, parameters: JsonObject): JsonElement {
            sent.add(method to parameters)
            return Json.parseToJsonElement(responses.next())
        }
    }

    @Test
    fun lostRevocationReplyRechecksOnlyTheReviewedDeviceOnTheSameAccount() = runTest {
        val page = """
            {"entries":[{"reviewId":"$id","profileId":"member","displayName":"Alex","operatorId":"$key",
            "role":"reader","agentId":"main","scopes":["operator.read"],"state":"activated"}]}
        """.trimIndent()
        val original = Link(page).apply { methods = setOf(PERSONAL_DEVICES) }
        val reader = PersonalDevices(original)
        val decision = DeviceDecision(reader.load().single(), DeviceAction.Revoke)
        val check = RevocationCheck(decision, original)
        assertThat(runCatching { reader.decide(decision) }.isFailure).isTrue()
        assertThat(original.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"revoke","reviewId":"$id"}"""))
        assertThat(runCatching { reader.decide(decision) }.isFailure).isTrue()
        assertThat(original.sent).hasSize(2)
        val expected = Json.parseToJsonElement("""{"operation":"checkRevocation","profileId":"member","operatorId":"$key"}""")
        for (reply in listOf("""{"revoked":true}""", """{"revoked":false}""", """{"revoked":"true"}""", """{"revoked":true,"extra":1}""", "{}")) {
            val fresh = Link(reply).apply { methods = setOf(PERSONAL_DEVICES) }
            assertThat(check.confirmed(fresh)).isEqualTo(reply == """{"revoked":true}""")
            assertThat(fresh.sent.single().first).isEqualTo(PERSONAL_DEVICES)
            assertThat(fresh.sent.single().second).isEqualTo(expected)
        }
        for (other in listOf(
            Link(),
            Link().apply {
                methods = setOf(PERSONAL_DEVICES)
                channelAccountId = "other"
            },
            Link().apply {
                methods = setOf(PERSONAL_DEVICES)
                operatorId = "another"
            },
        )) {
            assertThat(runCatching { check.confirmed(other) }.isFailure).isTrue()
            assertThat(other.sent).isEmpty()
        }
        assertThat(runCatching { RevocationCheck(decision, Link().apply { channelAccountId = " " }) }.isFailure).isTrue()
        assertThat(runCatching { RevocationCheck(decision, Link().apply { operatorId = null }) }.isFailure).isTrue()
        val pending = Link(page.replace("activated", "approved")).apply { methods = setOf(PERSONAL_DEVICES) }
        val unapplied = DeviceDecision(PersonalDevices(pending).load().single(), DeviceAction.Revoke)
        assertThat(runCatching { RevocationCheck(unapplied, pending) }.isFailure).isTrue()
        assertThat(runCatching { RevocationCheck(DeviceDecision(decision.row, DeviceAction.AllowPairing), original) }.isFailure).isTrue()
    }

    private val agent = "personal-" + "c".repeat(32)
    private val plan = """{"agentId":"$agent","role":"$agent","name":"Sky","toolsEnabled":false,"scopes":["operator.read"]}"""
    private fun last(status: String) = plan.dropLast(1) + ""","status":"$status"}"""

    private val assigned = invite.replace("null", """"member","assignment":{"agentId":"main","displayName":"Example"}""")
    private val issued = EnrollmentRow(
        id, "member", "member", "default", "@member:example.org", 1234567890123,
        listOf("operator.questions", "operator.read"), null, EnrollmentRow.Assignment("Example", "main"),
    )

    @Test
    fun followsOnlyTheReviewedInvitationUntilASymbolComparisonIsAvailable() = runTest {
        val page = """{"entries":[$assigned]}"""
        val next = offeredRoom.replace("Test Person", "Example").dropLast(2) + ""","comparison":$comparison}}"""
        val link = Link(page, page, """{"entries":[$next]}""").apply { methods = methods + "users.enrollment.verify" }
        val reader = EnrollmentReview(link)
        val first = reader.load().single()
        val latest = reader.follow(first, CompletableDeferred()).single()
        assertThat(testScheduler.currentTime).isEqualTo(5_000L)
        assertThat(latest.room?.comparison?.symbols).hasSize(7)
        assertThat(reader.canFollow(first)).isFalse()
        assertThat(reader.canFollow(latest)).isFalse()
        assertThat(runCatching { reader.follow(latest, CompletableDeferred()) }.isFailure).isTrue()
        assertThat(link.sent.drop(1)).containsExactlyElementsIn(
            List(2) { "users.enrollment.list" to Json.parseToJsonElement("""{"invitationId":"$id"}""") },
        )
    }

    @Test
    fun waitStopsAtRoomDeviceVerificationOrWithdrawalWithoutAnyDecision() = runTest {
        val page = """{"entries":[$assigned]}"""
        val body = assigned.dropLast(1)
        val choices = """{"reviewId":"$request","conversationId":"!a:example.org"},{"reviewId":"$id","conversationId":"!b:example.org"}"""
        for (next in listOf(
            offeredRoom.replace("Test Person", "Example"),
            """$body,"roomChoices":[$choices]}""",
            """$body,"requestId":"$request","peerDeviceId":"phone","operatorId":"$key"}""",
            """$body,"verification":{"peerDeviceId":"NEW","status":"complete"}}""",
            "",
        )) {
            val link = Link(page, """{"entries":[$next]}""").apply { methods = methods + "users.enrollment.join" }
            val reader = EnrollmentReview(link)
            val first = reader.load().single()
            val result = reader.follow(first, CompletableDeferred())
            assertThat(result.isEmpty()).isEqualTo(next.isEmpty())
            assertThat(reader.canFollow(first)).isFalse()
            assertThat(link.sent.map { it.first }).containsExactly("users.enrollment.list", "users.enrollment.list")
        }
    }

    @Test
    fun noBackgroundPollingAfterStopCancellationOrBudget() = runTest {
        val page = """{"entries":[$assigned]}"""
        val link = Link(*Array(20) { page })
        val reader = EnrollmentReview(link)
        val first = reader.load().single()
        val stop = CompletableDeferred<Unit>()
        val waiting = async { reader.follow(first, stop) }
        testScheduler.runCurrent()
        assertThat(link.sent).hasSize(2)
        stop.complete(Unit)
        val latest = waiting.await().single()
        assertThat(reader.canFollow(latest)).isTrue()
        assertThat(reader.canFollow(first)).isFalse()
        val cancelled = async { reader.follow(latest, CompletableDeferred()) }
        testScheduler.runCurrent()
        cancelled.cancel()
        testScheduler.advanceUntilIdle()
        assertThat(link.sent).hasSize(3)
        val current = reader.load().single()
        reader.follow(current, CompletableDeferred())
        assertThat(link.sent).hasSize(16)
        assertThat(testScheduler.currentTime).isEqualTo(55_000L)
        assertThat(link.sent.all { it.first == "users.enrollment.list" }).isTrue()
    }

    @Test
    fun waitRejectsReplacementWrongChannelAndReusedReceipts() = runTest {
        val page = """{"entries":[$assigned]}"""
        for (invalid in listOf(page.replace(id, request), page.replace("Example", "Changed"), page.replace("default", "other"))) {
            val link = Link(page, invalid)
            val reader = EnrollmentReview(link)
            val first = reader.load().single()
            assertThat(runCatching { reader.follow(first, CompletableDeferred()) }.isFailure).isTrue()
            assertThat(reader.canFollow(first)).isFalse()
            assertThat(runCatching { reader.decide(first, EnrollmentDecision.Revoke) }.isFailure).isTrue()
            assertThat(link.sent).hasSize(2)
        }
        val other = Link(page).apply { channelAccountId = "other" }
        val reader = EnrollmentReview(other)
        val row = reader.load().single()
        assertThat(reader.canFollow(row)).isFalse()
        assertThat(runCatching { reader.follow(row, CompletableDeferred()) }.isFailure).isTrue()
        assertThat(other.sent).hasSize(1)
    }

    @Test
    fun readsDelayedComparisonWithoutRepeatingItOrGrantingAccess() = runTest {
        val fields = assigned.dropLast(1)
        fun page(status: String) = """{"entries":[$fields,"verification":{"peerDeviceId":"NEW","status":"$status"}}]}"""
        for ((wire, expected) in listOf("complete" to EnrollmentRow.Status.Complete, "failed" to EnrollmentRow.Status.Failed)) {
            val link = Link(page("pending"), page(wire))
            val reader = EnrollmentReview(link)
            val first = reader.load(invitation = issued).single()
            assertThat(first.verification).isEqualTo(EnrollmentRow.Verification("NEW", EnrollmentRow.Status.Pending))
            val last = reader.load(invitation = issued).single()
            assertThat(last.verification).isEqualTo(EnrollmentRow.Verification("NEW", expected))
            assertThat(last.room).isNull()
            assertThat(last.applicant).isNull()
            assertThat(runCatching { reader.decide(last, approve) }.isFailure).isTrue()
            assertThat(link.sent.map { it.first }).isEqualTo(List(2) { "users.enrollment.list" })
        }
        for (invalid in listOf(
            page("approved"),
            page("failed").replace("NEW", "bad device"),
            page("complete").replace("NEW", "x".repeat(129)),
            page("complete").replace("NEW", """NEW","detail":"unexpected"""),
            page("complete").replace(""""verification":""", """"room":{},"verification":"""),
            page("complete").replace(""""verification":""", """"requestId":"$request","peerDeviceId":"phone","operatorId":"$key","verification":"""),
        )) {
            assertThat(runCatching { EnrollmentReview(Link(invalid)).load(invitation = issued) }.isFailure).isTrue()
        }
    }

    @Test
    fun continuesOnlyTheIssuedInvitationThroughRoomVerificationAndDeviceReview() = runTest {
        val join = assigned.dropLast(1) + ""","room":{"reviewId":"$request","conversationId":"!private:test"}}"""
        val device = applicant.replace("null", """"member","assignment":{"agentId":"main","displayName":"Example"}""")
        val link = Link(
            """{"entries":[$join]}""",
            """{"id":"$id","reviewId":"$request","submitted":true}""",
            """{"entries":[$device]}""",
            receipt,
        )
        link.methods = link.methods + "users.enrollment.join"
        val reader = EnrollmentReview(link)
        val room = reader.load(invitation = issued).single()
        assertThat(reader.decide(room, EnrollmentDecision.Join).endsInvitation).isFalse()
        val pending = reader.load(invitation = issued).single()
        assertThat(reader.decide(pending, approve).endsInvitation).isTrue()
        assertThat(link.sent.filter { it.first == "users.enrollment.list" }.map { it.second }).isEqualTo(
            List(2) { Json.parseToJsonElement("""{"invitationId":"$id"}""") },
        )
        assertThat(link.sent.last().second).isEqualTo(
            Json.parseToJsonElement("""{"requestId":"$request","approve":true,"approvedScopes":["operator.read"]}"""),
        )
        assertThat(EnrollmentResult.entries.filter { it.endsInvitation }).containsExactly(
            EnrollmentResult.Approved, EnrollmentResult.Discarded, EnrollmentResult.Rejected, EnrollmentResult.Withdrawn,
        )
    }

    @Test
    fun rejectsReplacementsMixedPagesAndChangedAccountsBeforePresentingAnInvitation() = runTest {
        for (page in listOf(
            """{"entries":[$assigned],"next":"$id"}""",
            """{"entries":[$assigned,$assigned]}""",
            """{"entries":[$assigned]}""".replace(id, request),
            """{"entries":[$assigned]}""".replace("main", "another"),
            """{"entries":[$assigned]}""".replace("@member", "@other"),
            """{"entries":[$assigned]}""".replace("default", "other"),
            """{"entries":[$assigned]}""".replace("1234567890123", "1234567890124"),
        )) {
            val link = Link("""{"entries":[$assigned]}""", page)
            val reader = EnrollmentReview(link)
            val first = reader.load(invitation = issued).single()
            assertThat(runCatching { reader.load(invitation = issued) }.isFailure).isTrue()
            assertThat(runCatching { reader.decide(first, EnrollmentDecision.Revoke) }.isFailure).isTrue()
            assertThat(link.sent).hasSize(2)
        }
        val link = Link("""{"entries":[]}""")
        val review = EnrollmentReview(link)
        assertThat(review.load(invitation = issued)).isEmpty()
        link.channelAccountId = "changed"
        assertThat(runCatching { review.load(invitation = issued) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(1)
    }

    @Test
    fun filtersEveryInboxPageByPersonAndRevisionAndRevokesOnlyTheChosenInvitation() = runTest {
        val person = ManagementDirectory.Person("member", "Example", false, false, true, null, null, "default", false, null, 0, 123)
        val second = invite.replace(id, request)
        val link = Link("""{"entries":[$invite],"next":"$id"}""", """{"entries":[$second]}""", """{"revoked":true}""")
        val reader = EnrollmentReview(link)
        val rows = reader.load(person)
        assertThat(link.sent.map { it.second }).containsExactly(
            Json.parseToJsonElement("""{"profileId":"member","updatedAt":123}"""),
            Json.parseToJsonElement("""{"profileId":"member","updatedAt":123,"after":"$id"}"""),
        ).inOrder()
        assertThat(reader.decide(rows.last(), EnrollmentDecision.Revoke)).isEqualTo(EnrollmentResult.Withdrawn)
        assertThat(link.sent.last()).isEqualTo("users.enrollment.revoke" to Json.parseToJsonElement("""{"id":"$request"}"""))
        assertThat(runCatching { reader.decide(rows.first(), EnrollmentDecision.Revoke) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(3)
    }

    @Test
    fun rejectsCrossProfilePagesAndClearsPreviousReviewOnReload() = runTest {
        val person = ManagementDirectory.Person("member", "Example", false, false, true, null, null, "default", false, null, 0, 123)
        val other = invite.replace(id, request).replace("member", "other")
        val link = Link("""{"entries":[$invite]}""", """{"entries":[$invite],"next":"$id"}""", """{"entries":[$other]}""", """{"entries":[]}""")
        val review = EnrollmentReview(link)
        val previous = review.load(person).single()
        assertThat(runCatching { review.load(person) }.isFailure).isTrue()
        assertThat(runCatching { review.decide(previous, EnrollmentDecision.Revoke) }.isFailure).isTrue()
        assertThat(review.load(person)).isEmpty()
        assertThat(link.sent.map { it.first }.toSet()).containsExactly("users.enrollment.list")
        assertThat(link.sent).hasSize(4)
    }

    @Test
    fun personalAgentOnlyConfirmsTheExactProposalOnce() = runTest {
        val link = Link("""{"status":"none"}""", plan, last("configured")).apply { methods = setOf(PERSONAL_AGENT) }
        val service = PersonalAgentSetup(link)
        assertThat(service.status()).isNull()
        val offer = service.preview("Sky")
        assertThat(runCatching { service.create(offer.copy()) }.isFailure).isTrue()
        assertThat(service.create(offer)).isEqualTo(AgentReceipt(offer, AgentReceipt.State.Configured))
        assertThat(runCatching { service.create(offer) }.isFailure).isTrue()
        val expected = """{"operation":"apply","agentId":"$agent"}"""
        assertThat(link.sent.last()).isEqualTo(PERSONAL_AGENT to Json.parseToJsonElement(expected))
        assertThat(link.sent).hasSize(3)
    }

    @Test
    fun personalAgentDeviceOptionSurvivesReopeningAndMustMatchTheInvitation() = runTest {
        val scopes = listOf("operator.pairing.personal", "operator.read")
        val response = plan.replace("\"operator.read\"", "\"operator.pairing.personal\",\"operator.read\"")
        val configured = response.dropLast(1) + ""","status":"configured"}"""
        val link = Link(response, configured).apply { methods = setOf(PERSONAL_AGENT) }
        val service = PersonalAgentSetup(link)
        val choice = service.preview("Sky", pairing = true)
        assertThat(choice.scopes).isEqualTo(scopes)
        assertThat(link.sent.single().second["scopes"]).isEqualTo((Json.parseToJsonElement(response) as JsonObject)["scopes"])
        val receipt = service.create(choice)
        assertThat(link.sent.last().second.keys).containsExactly("operation", "agentId")
        val reopened = PersonalAgentSetup(Link(configured, configured).apply { methods = setOf(PERSONAL_AGENT) })
        assertThat(reopened.status(choice)).isEqualTo(receipt)
        assertThat(reopened.status(choice.copy(pairing = false))).isNull()
        val role = MemberRole(agent, agent, scopes)
        val less = role.copy(scopes = listOf("operator.read"))
        assertThat(receipt.matchingRole(listOf(less, role))).isSameInstanceAs(role)
        assertThat(runCatching { receipt.matchingRole(listOf(less)) }.isFailure).isTrue()
        for ((requested, answer) in listOf(
            false to response,
            true to plan,
            true to response.replace("operator.pairing.personal", "operator.pairing"),
            true to response.replace("operator.read", "operator.questions"),
            true to response.replace("operator.pairing.personal", "operator.approvals"),
        )) {
            val session = Link(answer).apply { methods = setOf(PERSONAL_AGENT) }
            assertThat(runCatching { PersonalAgentSetup(session).preview("Sky", pairing = requested) }.isFailure).isTrue()
            assertThat(session.sent).hasSize(1)
        }
    }

    @Test
    fun personalAgentShortcutRequiresTheIdenticalCurrentRole() {
        val receipt = AgentReceipt(AgentProposal("Sky", agent), AgentReceipt.State.Configured)
        val matching = MemberRole(agent, agent, listOf("operator.read"))
        val other = listOf(matching.copy(name = "member"), matching.copy(agent = "main"), matching.copy(scopes = listOf("operator.admin")))
        assertThat(receipt.matchingRole(other + matching)).isSameInstanceAs(matching)
        assertThat(runCatching { receipt.matchingRole(other) }.isFailure).isTrue()
        val stale = receipt.copy(state = AgentReceipt.State.CheckConfig)
        assertThat(runCatching { stale.matchingRole(listOf(matching)) }.isFailure).isTrue()
    }

    @Test
    fun personalAgentLostReplyDoesNotResubmit() = runTest {
        val link = Link(plan).apply { methods = setOf(PERSONAL_AGENT) }
        val service = PersonalAgentSetup(link)
        val offer = service.preview("Sky")
        repeat(2) { assertThat(runCatching { service.create(offer) }.isFailure).isTrue() }
        assertThat(link.sent).hasSize(2)
        val next = Link(last("unconfirmed"), last("check_config")).apply { methods = setOf(PERSONAL_AGENT) }
        val reopened = PersonalAgentSetup(next)
        assertThat(reopened.status()?.state).isEqualTo(AgentReceipt.State.Unconfirmed)
        assertThat(reopened.status()?.state).isEqualTo(AgentReceipt.State.CheckConfig)
        assertThat(next.sent.map { it.second.toString() }.distinct()).containsExactly("""{"operation":"status"}""")
    }

    @Test
    fun personalAgentRecheckOnlyAcceptsTheSubmittedAgentAndNeverWrites() = runTest {
        val expected = AgentProposal("Sky", agent)
        val ready = last("configured")
        val link = Link(
            """{"status":"none"}""",
            ready.replace(agent, "personal-" + "d".repeat(32)),
            ready.replace("Sky", "Other"),
            last("unconfirmed"),
            last("check_config"),
            ready,
        ).apply { methods = setOf(PERSONAL_AGENT) }
        val service = PersonalAgentSetup(link)
        repeat(3) { assertThat(service.status(expected)).isNull() }
        assertThat(service.status(expected)?.state).isEqualTo(AgentReceipt.State.Unconfirmed)
        assertThat(service.status(expected)?.state).isEqualTo(AgentReceipt.State.CheckConfig)
        assertThat(service.status(expected)).isEqualTo(AgentReceipt(expected, AgentReceipt.State.Configured))
        assertThat(link.sent).hasSize(6)
        assertThat(link.sent.distinct()).containsExactly(PERSONAL_AGENT to Json.parseToJsonElement("""{"operation":"status"}"""))
        link.methods = emptySet()
        assertThat(runCatching { service.status(expected) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(6)
    }

    @Test
    fun reconcilesOriginalReceiptAndShowsCurrentNameForAnExactMemberRole() = runTest {
        val expected = AgentProposal("Sky", agent)
        val ready = last("configured")
        val renamed = ready.dropLast(1) + ""","currentName":"Atlas Nova"}"""
        val link = Link(renamed, renamed, ready).apply { methods = setOf(PERSONAL_AGENT) }
        val service = PersonalAgentSetup(link)
        val checked = checkNotNull(service.status(expected))
        assertThat(checked.proposal).isEqualTo(expected)
        assertThat(checked.currentName).isEqualTo("Atlas Nova")
        assertThat(service.status(expected.copy(name = "Atlas Nova"))).isNull()
        assertThat(service.status()).isNotEqualTo(checked)
        val role = MemberRole(agent, agent, expected.scopes)
        val form = MemberForm("default", listOf(role, role.copy(agent = "main")), checked)
        assertThat(form.preparedName).isEqualTo("Atlas Nova")
        assertThat(form.roles.single()).isSameInstanceAs(role)
        assertThat(link.sent.distinct()).containsExactly(PERSONAL_AGENT to Json.parseToJsonElement("""{"operation":"status"}"""))
    }

    @Test
    fun rejectsAmbiguousRenamesOrChangesAtSetup() = runTest {
        val ready = last("configured")
        val renamed = ready.dropLast(1) + ""","currentName":"Atlas"}"""
        for (invalid in listOf(
            renamed.replace("configured", "unconfirmed"),
            renamed.replace("configured", "check_config"),
            renamed.replace("Atlas", "Sky"),
            renamed.replace("Atlas", "bad  value"),
            renamed.replace("Atlas", "a\\u202eb"),
            renamed.replace("\"Atlas\"", "null"),
            renamed.replace("\"Atlas\"", "false"),
            renamed.dropLast(1) + ""","extra":"unreviewed"}""",
        )) {
            val link = Link(invalid).apply { methods = setOf(PERSONAL_AGENT) }
            check(runCatching { PersonalAgentSetup(link).status() }.isFailure)
            assertThat(link.sent).hasSize(1)
        }
        val link = Link(plan, renamed).apply { methods = setOf(PERSONAL_AGENT) }
        val service = PersonalAgentSetup(link)
        for (name in listOf("two  spaces", "\${USER}", "a\u202eb")) {
            check(runCatching { service.preview(name) }.isFailure)
        }
        val choice = service.preview("Sky")
        check(runCatching { service.create(choice) }.isFailure)
        check(runCatching { service.create(choice) }.isFailure)
        assertThat(link.sent).hasSize(2)
    }

    @Test
    fun personalAgentRefusesUnknownAuthorityOrMismatchedPreview() = runTest {
        val unavailable = Link(plan)
        assertThat(runCatching { PersonalAgentSetup(unavailable).preview("Sky") }.isFailure).isTrue()
        assertThat(unavailable.sent).isEmpty()
        for (page in listOf(
            plan.replace("operator.read", "operator.admin"), plan.replace("false", "true"),
            plan.replace("Sky", "Other"), plan.replaceFirst(agent, "main"), last("configured"),
        )) {
            val service = PersonalAgentSetup(Link(page).apply { methods = setOf(PERSONAL_AGENT) })
            assertThat(runCatching { service.preview("Sky") }.isFailure).isTrue()
        }
    }

    private val deviceRow = """{"id":"lamp","name":"Lamp","provider":"test","kind":"light","agentGrants":["read"],"offered":false,"offerId":"$request"}"""
    private val offerPage = """{"entries":[$deviceRow]}"""
    private val pairDirectory = """{"entries":[{"reviewId":"$id","profileId":"member","displayName":"Example",
        "role":"member","agentId":"main","scopes":["operator.pairing.personal","operator.read"]}]}"""

    private val nodeId = "abcde123".repeat(8)
    private val nodePlan = """{"reviewId":"$id","planId":"$request","deviceId":"$nodeId","action":"assign","expiresAtMs":2000000000000,"unlistedFullPairing":true}"""
    private fun nodeLink(vararg responses: String) = Link(pairDirectory, *responses).apply {
        methods = setOf("users.enrollment.options", MANAGEMENT_NODES)
    }

    @Test
    fun nodeAssignmentRequiresTheReviewedFingerprintAndOneReceipt() = runTest {
        val link = nodeLink("""{"entries":[]}""", nodePlan, """{"reviewId":"$id","planId":"$request","applied":true}""")
        val editor = MemberNodes(link)
        editor.load(MemberRoles(link).load(MANAGEMENT_NODES).people.single())
        assertThat(nodeFingerprint(nodeId.uppercase().chunked(8).joinToString(" "))).isEqualTo(nodeId)
        for (invalid in listOf("12345678", nodeId.dropLast(1), nodeId + "a", "x".repeat(64))) {
            assertThat(nodeFingerprint(invalid)).isNull()
            assertThat(runCatching { editor.preview(NodeChoice(invalid, NodeAction.Assign)) }.isFailure).isTrue()
        }
        val plan = editor.preview(NodeChoice(nodeId, NodeAction.Assign))
        editor.apply(plan)
        assertThat(runCatching { editor.apply(plan) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(4)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"apply","reviewId":"$id","planId":"$request"}"""))
    }

    @Test
    fun nodeAssignmentCannotSubstitutePeerOrChangeActionOrRetryUnknownResult() = runTest {
        for (bad in listOf(nodePlan.replace(nodeId, key), nodePlan.replace("assign", "withdraw"), nodePlan.replace(id, request))) {
            val link = nodeLink("""{"entries":[]}""", bad)
            val editor = MemberNodes(link)
            editor.load(MemberRoles(link).load(MANAGEMENT_NODES).people.single())
            assertThat(runCatching { editor.preview(NodeChoice(nodeId, NodeAction.Assign)) }.isFailure).isTrue()
        }
        val link = nodeLink(
            """{"entries":[{"deviceId":"$nodeId","expiresAtMs":2000000000000}]}""",
            nodePlan.replace("assign", "withdraw"),
            """{"reviewId":"$id","planId":"$request","applied":false}""",
        )
        val editor = MemberNodes(link)
        editor.load(MemberRoles(link).load(MANAGEMENT_NODES).people.single())
        assertThat(runCatching { editor.preview(NodeChoice(nodeId, NodeAction.Assign)) }.isFailure).isTrue()
        val plan = editor.preview(NodeChoice(nodeId, NodeAction.Withdraw))
        repeat(2) { assertThat(runCatching { editor.apply(plan) }.isFailure).isTrue() }
        assertThat(link.sent).hasSize(4)
    }

    @Test
    fun lostNodeReplyCanOnlyBeCheckedWithFreshReadsForTheExactGrant() = runTest {
        val link = nodeLink("""{"entries":[]}""", nodePlan)
        val editor = MemberNodes(link)
        editor.load(MemberRoles(link).load(MANAGEMENT_NODES).people.single())
        val proposal = editor.preview(NodeChoice(nodeId, NodeAction.Assign))
        val expected = NodeReadback(proposal, link)
        assertThat(runCatching { editor.apply(proposal) }.isFailure).isTrue()
        val entry = """{"entries":[{"deviceId":"$nodeId","expiresAtMs":2000000000000}]}"""
        val fresh = pairDirectory.replace(id, request)
        fun read(page: String, person: String = fresh) = Link(person, page).apply { methods = link.methods }
        val check = read(entry)
        assertThat(expected.matches(check) { 1999999999999L }).isTrue()
        assertThat(check.sent.map { it.first }).containsExactly("users.enrollment.options", MANAGEMENT_NODES).inOrder()
        assertThat(check.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"list","reviewId":"$request"}"""))
        assertThat(expected.matches(read(entry)) { 2000000000000L }).isFalse()
        for (page in listOf(entry.replace(nodeId, key), entry.replace("200000", "200001"), """{"entries":[]}""")) {
            assertThat(expected.matches(read(page)) { 1L }).isFalse()
        }
        for (person in listOf(
            fresh.replace(""""profileId":"member"""", """"profileId":"other""""),
            fresh.replace(""""role":"member"""", """"role":"guest""""),
            fresh.replace("main", "other"),
            fresh.replace("operator.pairing.personal", "operator.questions"),
        )) {
            val changed = read(entry, person)
            assertThat(expected.matches(changed) { 1L }).isFalse()
            assertThat(changed.sent).hasSize(1)
        }
        for (other in listOf(
            read(entry).apply { operatorId = "other" },
            read(entry).apply { channelAccountId = "other" },
            read(entry).apply { methods = setOf("users.enrollment.options") },
        )) {
            assertThat(runCatching { expected.matches(other) }.isFailure).isTrue()
            assertThat(other.sent).isEmpty()
        }
    }

    @Test
    fun interruptedNodeListingDiscardsEarlierRowsAndRequiresANewRead() = runTest {
        val ids = (1..9).map { it.toString(16).padStart(64, '0') }
        val rows = ids.map { """{"deviceId":"$it","binding":"linked"}""" }
        val first = """{"entries":[${rows.take(8).joinToString()}],"next":"${ids[7]}"}"""
        val last = """{"entries":[${rows.last()}]}"""
        val link = nodeLink(last, first, """{"error":"unavailable"}""", first, last)
        val editor = MemberNodes(link)
        val person = MemberRoles(link).load(MANAGEMENT_NODES).people.single()
        editor.load(person)
        assertThat(runCatching { editor.load(person) }.isFailure).isTrue()
        for (fingerprint in listOf(ids.first(), ids.last())) {
            assertThat(runCatching { editor.preview(NodeChoice(fingerprint, NodeAction.Unlink)) }.isFailure).isTrue()
        }
        assertThat(link.sent).hasSize(4)
        assertThat(editor.load(person).entries.map { it.id }).containsExactlyElementsIn(ids).inOrder()
        val requests = link.sent.drop(1).map { it.second }
        val start = Json.parseToJsonElement("""{"operation":"list","reviewId":"$id","includeBindings":true}""")
        val more = Json.parseToJsonElement("""{"operation":"list","reviewId":"$id","includeBindings":true,"after":"${ids[7]}"}""")
        assertThat(requests).containsExactly(start, start, more, start, more).inOrder()
    }

    @Test
    fun withdrawalReadbackRejectsIncompleteListingsAndReissuedGrants() = runTest {
        val entry = """{"entries":[{"deviceId":"$nodeId","expiresAtMs":2000000000000}]}"""
        val link = nodeLink(entry, nodePlan.replace("assign", "withdraw"))
        val editor = MemberNodes(link)
        editor.load(MemberRoles(link).load(MANAGEMENT_NODES).people.single())
        val expected = NodeReadback(editor.preview(NodeChoice(nodeId, NodeAction.Withdraw)), link)
        val empty = """{"entries":[]}"""
        assertThat(expected.matches(nodeLink(empty))).isTrue()
        val first = entry.replace(nodeId, key).dropLast(1) + ""","next":"$key"}"""
        assertThat(expected.matches(nodeLink(first, entry.replace("200000", "200001")))).isFalse()
        for (bad in listOf(nodeLink(first), nodeLink(first, empty), nodeLink(first, entry.replace(nodeId, key)),
            nodeLink("""{"entries":[],"partial":true}"""), nodeLink(entry.replace("expiresAtMs", "other")),
        )) {
            assertThat(runCatching { expected.matches(bad) }.isFailure).isTrue()
        }
    }

    @Test
    fun losingPersonalPairingStillAllowsTheOwnerToRemoveButNotGrant() = runTest {
        val people = pairDirectory.replace("\"operator.pairing.personal\",", "")
        val linked = """{"entries":[{"deviceId":"$nodeId","binding":"linked","expiresAtMs":2000000000000}]}"""
        val plan = """{"reviewId":"$id","planId":"$request","deviceId":"$nodeId","action":"unlink","affected":[]}"""
        val session = Link(people, linked, plan).apply { methods = setOf("users.enrollment.options", MANAGEMENT_NODES) }
        val editor = MemberNodes(session)
        val person = MemberRoles(session).load(MANAGEMENT_NODES).people.single()
        assertThat(editor.load(person).canAssign).isFalse()
        assertThat(runCatching { editor.preview(NodeChoice("b".repeat(64), NodeAction.Assign)) }.isFailure).isTrue()
        val proposed = editor.preview(NodeChoice(nodeId, NodeAction.Unlink))
        assertThat(proposed.choice.action).isEqualTo(NodeAction.Unlink)
        val stale = Link(people, linked.replace("linked", "available")).apply { methods = session.methods }
        val reduced = MemberNodes(stale)
        reduced.load(MemberRoles(stale).load(MANAGEMENT_NODES).people.single())
        assertThat(runCatching { reduced.preview(NodeChoice(nodeId, NodeAction.Link)) }.isFailure).isTrue()
        assertThat(stale.sent).hasSize(2)
    }

    @Test
    fun nodeBindingRequiresExplicitFreshReviewAndGrantsRemainSeparate() = runTest {
        val available = """{"entries":[{"deviceId":"$nodeId","expiresAtMs":2000000000000,"binding":"available"}]}"""
        val linked = """{"entries":[{"deviceId":"$nodeId","binding":"linked"}]}"""
        val details = """{"provider":"demo","agentGrants":["read","observe"]}"""
        val plan = """{"reviewId":"$id","planId":"$request","deviceId":"$nodeId","action":"link","affected":[$details]}"""
        val source = nodeLink(available, plan, """{"reviewId":"$id","planId":"$request","applied":true}""")
        val editor = MemberNodes(source)
        editor.load(MemberRoles(source).load(MANAGEMENT_NODES).people.single())
        assertThat(runCatching { editor.preview(NodeChoice(nodeId, NodeAction.Unlink)) }.isFailure).isTrue()
        val confirmation = editor.preview(NodeChoice(nodeId, NodeAction.Link))
        assertThat(confirmation.affected).containsExactly(NodeImpact("demo", setOf(AgentGrant.Read, AgentGrant.Observe)))
        val readback = NodeReadback(confirmation, source)
        editor.apply(confirmation)
        assertThat(runCatching { editor.apply(confirmation) }.isFailure).isTrue()
        assertThat(readback.matches(nodeLink(available))).isFalse()
        assertThat(readback.matches(nodeLink(linked))).isTrue()
        val removing = nodeLink(linked, plan.replace("link", "unlink"))
        val next = MemberNodes(removing)
        next.load(MemberRoles(removing).load(MANAGEMENT_NODES).people.single())
        assertThat(runCatching { next.preview(NodeChoice(nodeId, NodeAction.Withdraw)) }.isFailure).isTrue()
        val remove = NodeReadback(next.preview(NodeChoice(nodeId, NodeAction.Unlink)), removing)
        assertThat(remove.matches(nodeLink(linked))).isFalse()
        assertThat(remove.matches(nodeLink("""{"entries":[]}"""))).isTrue()
        for (invalid in listOf(
            plan.replace("observe", "unknown"), plan.replace("demo", "invalid value"),
            plan.replace("link", "unlink"), plan.replace(details, "$details,$details"), plan.replace(nodeId, key),
            plan.replace("provider", "raw"), plan.replace("affected", "unexpected"),
        )) {
            val session = nodeLink(available, invalid)
            val bad = MemberNodes(session)
            bad.load(MemberRoles(session).load(MANAGEMENT_NODES).people.single())
            assertThat(runCatching { bad.preview(NodeChoice(nodeId, NodeAction.Link)) }.isFailure).isTrue()
        }
    }

    private fun offerLink(vararg responses: String) = Link(*responses).apply {
        methods = setOf("users.enrollment.options", MANAGEMENT_OFFERS)
    }

    @Test
    fun lostLocationReplyChecksVisibilityAndDelegationWithoutReapplying() = runTest {
        fun link(vararg pages: String) = Link(pairDirectory, *pages).apply { methods = setOf(MemberInvitation.OPTIONS, MANAGEMENT_SITES) }
        fun page(visible: Boolean, delegated: Boolean, actions: String = "") =
            """{"hasInventory":true,"entries":[{"id":"s","name":"Home","visible":$visible,"delegated":$delegated,"actions":{$actions}}]}"""
        val hidden = page(false, false)
        val visible = page(true, false)
        val delegated = page(true, true)
        for ((action, result) in mapOf(
            SiteAction.Show to R.string.site_now_visible, SiteAction.Hide to R.string.site_now_hidden,
            SiteAction.Grant to R.string.site_now_delegated, SiteAction.Revoke to R.string.site_now_visible,
        )) {
            val original = page(action != SiteAction.Show, action == SiteAction.Revoke, """"${action.wire}":"$request"""")
            val source = link(original)
            val editor = MemberSites(source)
            val form = editor.load(MemberRoles(source).load(MANAGEMENT_SITES).people.single())
            val choice = form.sites.single().actions.single()
            val expected = SiteReadback(form, choice, source)
            assertThat(runCatching { editor.apply(choice) }.isFailure).isTrue()
            val wanted = when (action) {
                SiteAction.Hide -> hidden
                SiteAction.Grant -> delegated
                else -> visible
            }
            val retry = link(wanted)
            assertThat(expected.read(retry)).isEqualTo(result)
            assertThat(retry.sent).hasSize(2)
            assertThat(retry.sent.last().second.identifier("operation")).isEqualTo("list")
            assertThat(expected.read(link(original))).isEqualTo(R.string.site_changed)
            assertThat(expected.read(link(wanted.replace("\"s\"", "\"other\"")))).isEqualTo(R.string.site_inconclusive)
            assertThat(expected.read(link(hidden.replace("true", "false")))).isEqualTo(R.string.site_inconclusive)
            if (action == SiteAction.Show) assertThat(expected.read(link(delegated))).isEqualTo(R.string.site_changed)
            if (action == SiteAction.Revoke) assertThat(expected.read(link(hidden))).isEqualTo(R.string.site_changed)
        }
    }

    @Test
    fun inventoryCreationRequiresPositiveEvidenceEvenWhenCreationIsUnavailable() = runTest {
        fun link(vararg pages: String) = Link(pairDirectory, *pages).apply { methods = setOf(MemberInvitation.OPTIONS, MANAGEMENT_SITES) }
        val empty = """{"hasInventory":false,"entries":[]}"""
        val initialized = empty.replace("false", "true")
        val source = link("""{"hasInventory":false,"createId":"$id","entries":[]}""")
        val editor = MemberSites(source)
        val form = editor.load(MemberRoles(source).load(MANAGEMENT_SITES).people.single())
        val choice = checkNotNull(form.create)
        val expected = SiteReadback(form, choice, source)
        assertThat(runCatching { editor.apply(choice) }.isFailure).isTrue()
        assertThat(expected.read(link(initialized))).isEqualTo(R.string.site_inventory_present)
        assertThat(expected.read(link(empty))).isEqualTo(R.string.site_changed)
        assertThat(expected.read(link("""{"entries":[]}"""))).isEqualTo(R.string.site_inconclusive)
        val first = """{"hasInventory":true,"entries":[{"id":"s","name":"Home","visible":false,"delegated":false,"actions":{}}],"next":"$id"}"""
        for (invalid in listOf(
            link(initialized.replace("true", "\"true\"")),
            link("""{"hasInventory":true,"createId":"$id","entries":[]}"""),
            link(first, empty),
        )) {
            assertThat(runCatching { expected.read(invalid) }.isFailure).isTrue()
        }
    }

    @Test
    fun siteDelegationRequiresAnExactChoiceAndReceiptAndAllowsRevocationAfterRoleLoss() = runTest {
        val row = """{"id":"s","name":"Home","visible":true,"delegated":false,"actions":{"grant":"$request"}}"""
        val choices = """{"entries":[$row]}"""
        val approved = """{"reviewId":"$id","choiceId":"$request","action":"grant"}"""
        fun siteLink(vararg responses: String) = Link(*responses).apply {
            methods = setOf("users.enrollment.options", MANAGEMENT_SITES)
        }
        val link = siteLink(pairDirectory, choices, approved)
        val person = MemberRoles(link).load(MANAGEMENT_SITES).people.single()
        val editor = MemberSites(link)
        val choice = editor.load(person).sites.single().actions.single()
        assertThat(runCatching { editor.apply(choice.copy()) }.isFailure).isTrue()
        editor.apply(choice)
        assertThat(runCatching { editor.apply(choice) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(3)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"apply","reviewId":"$id","choiceId":"$request"}"""))
        val revoke = siteLink(directory, choices.replace("false", "true").replace("grant", "revoke"), approved.replace("grant", "revoke"))
        val previous = MemberRoles(revoke).load(MANAGEMENT_SITES).people.single()
        val removal = MemberSites(revoke)
        removal.apply(removal.load(previous).sites.single().actions.single())
        assertThat(runCatching { MemberSites(siteLink(choices)).load(previous) }.isFailure).isTrue()
        val duplicate = siteLink("""{"entries":[$row,$row]}""")
        assertThat(runCatching { MemberSites(duplicate).load(person) }.isFailure).isTrue()
        val mismatch = MemberSites(siteLink(choices, approved.replace("grant", "hide")))
        val selected = mismatch.load(person).sites.single().actions.single()
        assertThat(runCatching { mismatch.apply(selected) }.isFailure).isTrue()
        assertThat(runCatching { mismatch.apply(selected) }.isFailure).isTrue()
    }

    @Test

    fun firstInventoryOffersOnlyConfirmedActionsAndRejectsCrossPageConfusion() = runTest {
        val row = """{"id":"s","name":"Home","visible":false,"delegated":false,"actions":{"show":"$request"}}"""
        val choices = """{"createId":"$key","entries":[$row]}"""
        fun siteLink(vararg responses: String) = Link(*responses).apply {
            methods = setOf("users.enrollment.options", MANAGEMENT_SITES)
        }
        val link = siteLink(pairDirectory, choices, """{"reviewId":"$id","choiceId":"$request","action":"show"}""")
        val person = MemberRoles(link).load(MANAGEMENT_SITES).people.single()
        val editor = MemberSites(link)
        val form = editor.load(person)
        val choice = form.sites.single().actions.single()
        assertThat(choice.action).isEqualTo(SiteAction.Show)
        assertThat(form.create?.action).isEqualTo(SiteAction.Create)
        editor.apply(choice)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"apply","reviewId":"$id","choiceId":"$request"}"""))
        assertThat(runCatching { editor.apply(checkNotNull(form.create)) }.isFailure).isTrue()
        val empty = MemberSites(siteLink("""{"createId":"$request","entries":[]}""", """{"reviewId":"$id","choiceId":"$request","action":"create"}"""))
        empty.apply(checkNotNull(empty.load(person).create))
        val first = """{"entries":[$row],"next":"$id"}"""
        for (invalid in listOf(
            choices.replace("show", "grant"), choices.replace("show", "create"), choices.replace("show", "unknown"),
            choices.replace(key, request), choices.replace("false", "true"),
        )) {
            assertThat(runCatching { MemberSites(siteLink(invalid)).load(person) }.isFailure).isTrue()
        }
        assertThat(runCatching { MemberSites(siteLink(first, choices)).load(person) }.isFailure).isTrue()
    }

    @Test
    fun lostOfferReceiptOnlyReadsTheExactOfferAndCannotConfuseAcceptanceWithWithdrawal() = runTest {
        val offered = offerPage.replace("false", "true")
        val fresh = pairDirectory.replace(id, request)
        for (adding in listOf(true, false)) {
            val current = if (adding) offerPage else offered
            val wanted = if (adding) offered else offerPage
            val original = offerLink(pairDirectory, current)
            val editor = MemberOffers(original)
            val form = editor.load(MemberRoles(original).load(MANAGEMENT_OFFERS).people.single())
            val choice = form.choices.single()
            val expected = OfferReadback(form, choice, original)
            assertThat(runCatching { editor.apply(choice) }.isFailure).isTrue()
            assertThat(original.sent.last().second.identifier("operation")).isEqualTo("apply")
            val retry = offerLink(fresh, wanted)
            assertThat(expected.read(retry)).isEqualTo(if (adding) R.string.offer_present else R.string.offer_absent)
            assertThat(retry.sent.map { it.first }).containsExactly(MemberInvitation.OPTIONS, MANAGEMENT_OFFERS).inOrder()
            assertThat(retry.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"list","reviewId":"$request"}"""))
            assertThat(expected.read(offerLink(fresh, current))).isEqualTo(R.string.offer_changed)
            for (page in listOf(
                """{"entries":[]}""", wanted.replace("lamp", "second"), wanted.replace("test", "another"),
                wanted.replace("light", "other"), wanted.replace("\"read\"", "\"read\",\"control\""),
            )) {
                assertThat(expected.read(offerLink(fresh, page))).isEqualTo(R.string.offer_inconclusive)
            }
            val missing = offerLink(fresh, """{"entries":[$deviceRow],"next":"$id"}""")
            assertThat(runCatching { expected.read(missing) }.isFailure).isTrue()
            assertThat(missing.sent.drop(1).all { it.second.identifier("operation") == "list" }).isTrue()
            for (person in listOf(fresh.replace("main", "other"), fresh.replace("member", "other"), directory)) {
                val changed = offerLink(person)
                assertThat(expected.read(changed)).isEqualTo(R.string.screen_member_changed)
                assertThat(changed.sent).hasSize(1)
            }
            for (other in listOf(
                offerLink(fresh).apply { operatorId = "other" },
                offerLink(fresh).apply { channelAccountId = "other" },
                offerLink(fresh).apply { methods = setOf(MemberInvitation.OPTIONS) },
            )) {
                assertThat(runCatching { expected.read(other) }.isFailure).isTrue()
                assertThat(other.sent).isEmpty()
            }
        }
    }

    @Test
    fun memberOfferBindsExactDeviceAndReceiptOnce() = runTest {
        val link = offerLink(directory, pairDirectory, offerPage, """{"reviewId":"$id","offerId":"$request","offered":true}""")
        val people = MemberRoles(link)
        assertThat(people.load(MANAGEMENT_OFFERS).people.single().scopes).containsExactly("operator.read")
        val person = people.load(MANAGEMENT_OFFERS).people.single()
        val editor = MemberOffers(link)
        val choice = editor.load(person).choices.single()
        assertThat(runCatching { editor.apply(choice.copy()) }.isFailure).isTrue()
        editor.apply(choice)
        assertThat(runCatching { editor.apply(choice) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(4)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"apply","reviewId":"$id","offerId":"$request"}"""))
    }

    @Test
    fun readerAllowsOnlyWithdrawalOfPreviouslyOfferedDevices() = runTest {
        val link = offerLink(directory, offerPage.replace("false", "true"), """{"reviewId":"$id","offerId":"$request","offered":false}""")
        val member = MemberRoles(link).load(MANAGEMENT_OFFERS).people.single()
        val editor = MemberOffers(link)
        val form = editor.load(member)
        assertThat(form.canOffer).isFalse()
        val choice = form.choices.single()
        assertThat(choice.offered).isTrue()
        editor.apply(choice)
        assertThat(runCatching { editor.apply(choice) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(3)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"apply","reviewId":"$id","offerId":"$request"}"""))

        val invalid = offerLink(directory, offerPage)
        val reader = MemberRoles(invalid).load(MANAGEMENT_OFFERS).people.single()
        assertThat(runCatching { MemberOffers(invalid).load(reader) }.isFailure).isTrue()
        assertThat(invalid.sent).hasSize(2)
    }

    @Test
    fun memberOfferWithdrawsOnlyTheReviewedDeviceOnTheNextPage() = runTest {
        val nextRow = deviceRow.replace("lamp", "second").replace(request, id).replace("false", "true")
        val link = offerLink(
            pairDirectory,
            """{"entries":[$deviceRow],"next":"$request"}""",
            """{"entries":[$nextRow]}""",
            """{"reviewId":"$id","offerId":"$id","offered":false}""",
        )
        val person = MemberRoles(link).load(MANAGEMENT_OFFERS).people.single()
        val editor = MemberOffers(link)
        val choice = editor.load(person).choices.last()
        assertThat(choice.offered).isTrue()
        assertThat(choice.device.id).isEqualTo("second")
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"list","reviewId":"$id","after":"$request"}"""))
        editor.apply(choice)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"apply","reviewId":"$id","offerId":"$id"}"""))
    }

    @Test
    fun memberOffersRejectDuplicatesUnknownRightsAndMismatchedResults() = runTest {
        for (page in listOf(offerPage.replace("read", "unknown"), offerPage.replace("false", "0"), """{"entries":[$deviceRow,$deviceRow]}""")) {
            val link = offerLink(pairDirectory, page)
            val person = MemberRoles(link).load(MANAGEMENT_OFFERS).people.single()
            assertThat(runCatching { MemberOffers(link).load(person) }.isFailure).isTrue()
        }
        val link = offerLink(pairDirectory, offerPage, """{"reviewId":"$id","offerId":"$request","offered":false}""")
        val editor = MemberOffers(link)
        val choice = editor.load(MemberRoles(link).load(MANAGEMENT_OFFERS).people.single()).choices.single()
        repeat(2) { assertThat(runCatching { editor.apply(choice) }.isFailure).isTrue() }
        assertThat(link.sent).hasSize(3)
    }

    private val directory = """
        {"entries":[{"reviewId":"$id","profileId":"member","displayName":"Example",
        "role":"member","agentId":"main","scopes":["operator.read"]}]}
    """.trimIndent()
    private val alternative = """{"entries":[{"role":"helper","agentId":"main","scopes":["operator.read","operator.questions"]}]}"""
    private fun roleLink(vararg pages: String) = Link(*pages).apply { methods = setOf("users.enrollment.options", MANAGEMENT_ROLE) }

    @Test
    fun lostAssignmentReceiptChecksTheSameProfileWithoutReplayingTheSwitch() = runTest {
        val subject = ManagementDirectory.Person(
            "member", "Example", false, false, false, "member", "member", "assigned", false, listOf("main"), 0, 123, canSuspend = true,
        )
        val target = MemberRole("alternate", "another", listOf("operator.read"))
        val source = Link()
        val pending = MemberAccessCheck.agent(source, subject, target)
        val entry = """{"kind":"person","id":"member","name":"Example","updatedAt":456,"owner":false,"self":false,
            "pending":false,"canSuspend":true,"assignedRole":"alternate","role":"alternate","roleSource":"assigned","agents":["another"],"more":0}"""
        val sameName = entry.replace(""""id":"member"""", """"id":"different"""")
        fun fresh(vararg rows: String) = Link("""{"entries":[${rows.joinToString()}]}""").apply { methods = setOf(MANAGEMENT_DIRECTORY) }
        val original = entry.replace("alternate", "member").replace("another", "main")
        val verified = fresh(sameName, original)
        assertThat(pending.read(verified)).isEqualTo(R.string.member_access_previous)
        assertThat(verified.sent.single()).isEqualTo(MANAGEMENT_DIRECTORY to JsonObject(emptyMap()))
        assertThat(pending.read(fresh(entry))).isEqualTo(R.string.member_access_agent)
        assertThat(pending.read(fresh(entry.replace("alternate", "other")))).isEqualTo(R.string.member_access_other)
        assertThat(pending.read(fresh(entry.replace("another", "main")))).isEqualTo(R.string.member_access_other)
        assertThat(pending.read(fresh(sameName))).isEqualTo(R.string.screen_member_changed)
        assertThat(pending.read(fresh(entry.dropLast(1) + ""","suspended":true}"""))).isEqualTo(R.string.screen_member_changed)
        assertThat(runCatching { pending.read(fresh(entry, entry)) }.isFailure).isTrue()
        for (invalid in listOf(
            fresh(entry).apply { operatorId = "other" },
            fresh(entry).apply { channelAccountId = "other" },
            fresh(entry).apply { methods = setOf(MANAGEMENT_ASSIGNMENT) },
        )) {
            assertThat(runCatching { pending.read(invalid) }.isFailure).isTrue()
            assertThat(invalid.sent).isEmpty()
        }
        assertThat(source.sent).isEmpty()
    }

    @Test
    fun roleReadbackRequiresMatchingScopeCeilingAndNeverWrites() = runTest {
        val previous = MemberRole("member", "main", listOf("operator.read"), ExistingMember("member", "Example", id))
        val requested = MemberRole("helper", "main", listOf("operator.questions", "operator.read"))
        val link = roleLink()
        val pending = MemberAccessCheck.role(link, previous, requested)
        val wrongRights = directory.replace(""""role":"member"""", """"role":"helper"""")
        val updated = wrongRights.replace("""["operator.read"]""", """["operator.read","operator.questions"]""")
        val fresh = roleLink(updated).apply { methods = setOf(MemberInvitation.OPTIONS) }
        assertThat(pending.read(fresh)).isEqualTo(R.string.member_access_role)
        assertThat(fresh.sent.single()).isEqualTo(MemberInvitation.OPTIONS to Json.parseToJsonElement("""{"existing":true}"""))
        assertThat(pending.read(roleLink(directory))).isEqualTo(R.string.member_access_previous)
        assertThat(pending.read(roleLink(wrongRights))).isEqualTo(R.string.member_access_other)
        assertThat(pending.read(roleLink(updated.replace("main", "other")))).isEqualTo(R.string.member_access_other)
        assertThat(pending.read(roleLink("""{"entries":[]}"""))).isEqualTo(R.string.screen_member_changed)
        assertThat(runCatching { pending.read(roleLink(updated).apply { operatorId = null }) }.isFailure).isTrue()
        assertThat(runCatching { MemberAccessCheck.role(link.apply { channelAccountId = " " }, previous, requested) }.isFailure).isTrue()
        assertThat(link.sent).isEmpty()
    }

    @Test
    fun memberDeviceActionsBindEachReaderToOneReviewedProfile() = runTest {
        val target = ManagementDirectory.Person(
            "member", "Example", false, false, false, "member", "member", "assigned", false, listOf("main"), 0, 123, canSuspend = true,
        )
        val expected = Json.parseToJsonElement("""{"existing":true,"profileId":"member","updatedAt":123}""")
        val actions = setOf(MANAGEMENT_SITES, MANAGEMENT_OFFERS, MANAGEMENT_NODES)
        val available = actions + setOf(MANAGEMENT_DIRECTORY, MANAGEMENT_IMPACT, MemberInvitation.OPTIONS)
        for (method in actions) {
            val link = Link(pairDirectory, """{"entries":[]}""").apply { methods = available }
            val menu = checkNotNull(link.memberDeviceMenu(target, setOf(method)))
            assertThat(menu.methods).containsExactly(method)
            assertThat(link.sent.single().second).isEqualTo(expected)
            when (method) {
                MANAGEMENT_SITES -> MemberSites(link).load(menu.person)
                MANAGEMENT_OFFERS -> MemberOffers(link).load(menu.person)
                MANAGEMENT_NODES -> MemberNodes(link).load(menu.person)
            }
            assertThat(link.sent.map { it.first }).containsExactly(MemberInvitation.OPTIONS, method).inOrder()
            assertThat(link.sent.last().second.identifier("operation")).isEqualTo("list")
            assertThat(link.sent.last().second.identifier("reviewId")).isEqualTo(id)
        }
        val reader = Link(directory).apply { methods = available }
        val limited = checkNotNull(reader.memberDeviceMenu(target, actions))
        assertThat(limited.methods).containsExactly(MANAGEMENT_SITES, MANAGEMENT_NODES, MANAGEMENT_OFFERS)
        val pending = deviceActions(available) - MANAGEMENT_NODES
        assertThat(pending).containsExactly(MANAGEMENT_SITES, MANAGEMENT_OFFERS)
        val reduced = Link(pairDirectory).apply { methods = available - MANAGEMENT_OFFERS }
        assertThat(reduced.memberDeviceMenu(target, pending)?.methods).containsExactly(MANAGEMENT_SITES)
    }

    @Test
    fun personDeviceActionsRejectStaleAndUnrelatedAccessWithoutFallback() = runTest {
        val target = ManagementDirectory.Person(
            "member", "Example", false, false, false, "member", "member", "assigned", false, listOf("main"), 0, 123, canSuspend = true,
        )
        val actions = setOf(MANAGEMENT_SITES)
        val required = actions + setOf(MANAGEMENT_DIRECTORY, MANAGEMENT_IMPACT, MemberInvitation.OPTIONS)
        for (missing in required) {
            val link = Link(directory).apply { methods = required - missing }
            assertThat(runCatching { link.memberDeviceMenu(target, actions) }.isFailure).isTrue()
            assertThat(link.sent).isEmpty()
        }
        for (invalid in listOf(target.copy(self = true), target.copy(owner = true), target.copy(suspended = true), target.copy(archived = true))) {
            val link = Link(directory).apply { methods = required }
            assertThat(runCatching { link.memberDeviceMenu(invalid, actions) }.isFailure).isTrue()
            assertThat(link.sent).isEmpty()
        }
        for (wrong in listOf(directory.replace("Example", "Changed"), directory.replace("member", "other"), directory.replace("main", "different"))) {
            val link = Link(wrong).apply { methods = required }
            assertThat(runCatching { link.memberDeviceMenu(target, actions) }.isFailure).isTrue()
            assertThat(link.sent).hasSize(1)
        }
        val gone = Link("""{"entries":[]}""").apply { methods = required }
        assertThat(gone.memberDeviceMenu(target, actions)).isNull()
        assertThat(gone.sent).hasSize(1)
    }

    @Test
    fun bindsBothDirectoryActionsToOnePersonAndRevision() = runTest {
        val target = ManagementDirectory.Person(
            "member", "Example", false, false, false, "member", "member", "assigned", false, listOf("main"), 0, 123, canSuspend = true,
        )
        val expected = Json.parseToJsonElement("""{"existing":true,"profileId":"member","updatedAt":123}""")
        val link = roleLink(directory, alternative)
        val roles = MemberRoles(link)
        val person = roles.load(target = target).people.single()
        assertThat(link.sent.single().second).isEqualTo(expected)
        assertThat(roles.options(person).current).isEqualTo(person)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"options","reviewId":"$id"}"""))
        val client = issuing(directory, """{"id":"$id","profileId":"member","expiresAtMs":1234567890123}""")
        val service = MemberInvitation(client)
        val selected = service.options(existing = true, target = target).single()
        assertThat(client.sent.single().second).isEqualTo(expected)
        val draft = MemberDraft("Example", "@member:example.org", selected)
        assertThat(runCatching { service.issue(draft.copy(role = person)) }.isFailure).isTrue()
        assertThat(service.issue(draft).profile).isEqualTo("member")
        val sent = client.sent.last().second
        assertThat(sent.keys).doesNotContain("newProfile")
        assertThat(sent["existingProfile"]).isEqualTo(Json.parseToJsonElement("""{"profileId":"member","reviewId":"$id"}"""))
    }

    @Test
    fun rejectsStaleAndAmbiguousDirectoryChoicesWithoutSwitchingProfiles() = runTest {
        val target = ManagementDirectory.Person(
            "member", "Example", false, false, false, "member", "member", "assigned", false, listOf("main"), 0, 123, canSuspend = true,
        )
        val empty = """{"entries":[]}"""
        val link = issuing(directory, empty)
        val service = MemberInvitation(link)
        val choice = service.options(existing = true, target = target).single()
        assertThat(service.options(existing = true, target = target)).isEmpty()
        assertThat(runCatching { service.issue(MemberDraft("Example", "@member:example.org", choice)) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(2)
        val other = directory.replace(id, request).replace("member", "other")
        val rows = listOf(directory, other).joinToString(",") { it.substringAfter("[").substringBeforeLast("]") }
        for (page in listOf(
            directory.replace("Example", "Changed"),
            directory.replace("main", "different"),
            directory.replace("member", "other"),
            directory.replace(""""role":"member"""", """"role":"reader""""),
            directory.dropLast(1) + ""","next":"member"}""",
            """{"entries":[$rows]}""",
        )) {
            val probe = roleLink(page)
            assertThat(runCatching { MemberRoles(probe).load(target = target) }.isFailure).isTrue()
            assertThat(probe.sent).hasSize(1)
        }
        for (bad in listOf(
            target.copy(self = true), target.copy(owner = true), target.copy(pending = true), target.copy(suspended = true),
            target.copy(archived = true), target.copy(canSuspend = false), target.copy(agents = listOf("main", "other")),
        )) {
            val probe = issuing(directory)
            assertThat(runCatching { MemberInvitation(probe).options(existing = true, target = bad) }.isFailure).isTrue()
            assertThat(probe.sent).isEmpty()
        }
        val invalid = issuing(directory)
        assertThat(runCatching { MemberInvitation(invalid).options(target = target) }.isFailure).isTrue()
        assertThat(invalid.sent).isEmpty()
    }

    @Test
    fun missingReaderRequiresItsOwnReviewedOperationAndDoesNotAssign() = runTest {
        val role = "read-" + "a".repeat(32)
        val member = directory.replace("operator.read", """operator.read","operator.pairing.personal""")
        val plan = """{"entries":[],"newReadRole":"$role"}"""
        val response = """{"reviewId":"$id","role":"$role","outcome":"saved"}"""
        for (result in listOf(response, response.replace("saved", "check"), response.replace(role, "wrong"))) {
            val link = roleLink(member, plan, result)
            val editor = MemberRoles(link)
            val form = editor.options(editor.load().people.single())
            val reader = checkNotNull(form.newReader)
            assertThat(form.choices).isEmpty()
            assertThat(runCatching { editor.apply(reader.copy()) }.isFailure).isTrue()
            assertThat(runCatching { editor.apply(reader) }.isSuccess).isEqualTo(result == response)
            assertThat(runCatching { editor.apply(reader) }.isFailure).isTrue()
            assertThat(link.sent).hasSize(3)
            assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"createReadRole","reviewId":"$id","role":"$role"}"""))
        }
        for ((person, page) in listOf(
            directory to plan,
            member to plan.replace(role, "administrator"),
            member to plan.replace("[]", """[{"role":"read","agentId":"main","scopes":["operator.read"]}]"""),
        )) {
            val editor = MemberRoles(roleLink(person, page))
            assertThat(runCatching { editor.options(editor.load().people.single()) }.isFailure).isTrue()
        }
    }

    @Test
    fun personalRoleChangeUsesOnlyReviewedValuesAndIsNotRetried() = runTest {
        val link = roleLink(directory, alternative, """{"reviewId":"$id","role":"helper"}""")
        val editor = MemberRoles(link)
        val person = editor.load().people.single()
        assertThat(runCatching { editor.options(person.copy()) }.isFailure).isTrue()
        val role = editor.options(person).choices.single()
        assertThat(runCatching { editor.apply(role.copy()) }.isFailure).isTrue()
        editor.apply(role)
        assertThat(runCatching { editor.apply(role) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(3)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"apply","reviewId":"$id","role":"helper"}"""))
    }

    @Test
    fun personalRolesRejectCrossAgentEscalationAndLostReplies() = runTest {
        val missing = Link(directory)
        assertThat(runCatching { MemberRoles(missing).load() }.isFailure).isTrue()
        assertThat(missing.sent).isEmpty()
        for (invalid in listOf(
            alternative.replace("main", "someone"),
            alternative.replace("helper", "member"),
            alternative.replace("operator.questions", "operator.admin"),
        )) {
            val reader = MemberRoles(roleLink(directory, invalid))
            val person = reader.load().people.single()
            assertThat(runCatching { reader.options(person) }.isFailure).isTrue()
        }
        val link = roleLink(directory, alternative)
        val editor = MemberRoles(link)
        val role = editor.options(editor.load().people.single()).choices.single()
        repeat(2) { assertThat(runCatching { editor.apply(role) }.isFailure).isTrue() }
        assertThat(link.sent).hasSize(3)
    }

    private val login = """
        {"reviewId":"$id","profileId":"member","displayName":"Example","operatorId":"$key",
        "role":"member","agentId":"main","state":"activated","scopes":["operator.read"]}
    """.trimIndent()

    @Test
    fun suspendedProfilesExposeStoredAccessOnlyAndAllowTargetedWithdrawal() = runTest {
        val person = ManagementDirectory.Person(
            "member", "Example", false, false, false, "member", "member", "assigned", false, listOf("main"), 0, 123, suspended = true,
        )
        val frozen = login.replaceFirst("{", """{"suspended":true,""")
        fun page(row: String) = """{"entries":[$row]}"""
        fun deviceLink(row: String) = Link(page(row), """{"reviewId":"$id","revoked":true}""").apply { methods = setOf(PERSONAL_DEVICES) }
        for (row in listOf(frozen, frozen.replace("activated", "approved"), frozen.replaceFirst("{", """{"assignmentChanged":true,"""))) {
            for (target in listOf(null, person)) {
                val link = deviceLink(row)
                val reader = PersonalDevices(link, target)
                val selected = reader.load().single()
                assertThat(selected.suspended).isTrue()
                for (action in DeviceAction.entries.filter { it != DeviceAction.Revoke }) {
                    assertThat(runCatching { reader.decide(DeviceDecision(selected, action)) }.isFailure).isTrue()
                }
                reader.decide(DeviceDecision(selected, DeviceAction.Revoke))
                assertThat(link.sent).hasSize(2)
                assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"revoke","reviewId":"$id"}"""))
            }
        }
        for (target in listOf(person, person.copy(suspended = false))) {
            val reader = PersonalDevices(deviceLink(if (target.suspended) login else frozen), target)
            assertThat(runCatching { reader.load() }.isFailure).isTrue()
        }
        for (fields in listOf(
            """"suspended":false""", """"suspended":"true"""", """"suspended":null""",
            """"suspended":true,"pairingRequestedUntil":32""",
            """"suspended":true,"assignmentChanged":true,"confirmChatRole":"other"""",
            """"suspended":true,"limitedScopes":["operator.read"]""",
        )) {
            val link = deviceLink(login.replaceFirst("{", "{$fields,"))
            assertThat(runCatching { PersonalDevices(link).load() }.isFailure).isTrue()
            assertThat(link.sent).hasSize(1)
        }
    }

    @Test
    fun personalReviewNeverMixesProfilesOrOffersNewGrants() = runTest {
        val person = ManagementDirectory.Person("member", "Example", false, false, false, "member", "member", "assigned", false, listOf("main"), 0, 123)
        val page = """{"entries":[$login]}"""
        val link = Link(page, """{"reviewId":"$id","revoked":true}""").apply { methods = setOf(PERSONAL_DEVICES) }
        val reader = PersonalDevices(link, person)
        val selected = reader.load().single()
        assertThat(link.sent.single().second).isEqualTo(Json.parseToJsonElement("""{"operation":"list","subject":{"profileId":"member","updatedAt":123}}"""))
        assertThat(runCatching { reader.decide(DeviceDecision(selected, DeviceAction.AllowPairing)) }.isFailure).isTrue()
        reader.decide(DeviceDecision(selected, DeviceAction.Revoke))
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"revoke","reviewId":"$id"}"""))
        for (blocked in listOf(person.copy(owner = true), person.copy(self = true))) {
            assertThat(runCatching { PersonalDevices(link, blocked).load() }.isFailure).isTrue()
        }
        assertThat(link.sent).hasSize(2)
        val next = page.replace(id, "29080d39-baae-4079-b8cf-b49d43f95598").replace(key, "d".repeat(64))
        for (invalid in listOf(
            next.replace("member", "other"),
            next.replace("Example", "Changed"),
            next.replace("\"state\"", "\"pairingRequestedUntil\":123,\"state\""),
        )) {
            val pages = Link("""{"entries":[$login],"next":"$id"}""", invalid).apply { methods = setOf(PERSONAL_DEVICES) }
            val mixed = PersonalDevices(pages, person)
            assertThat(runCatching { mixed.load() }.isFailure).isTrue()
            assertThat(pages.sent).hasSize(2)
            assertThat((pages.sent.last().second as JsonObject)["subject"]).isEqualTo(person.impactSubject())
        }
    }

    @Test
    fun personalDeviceRequiresTheOriginalSelectionAndSendsNoCallerChosenFingerprint() = runTest {
        val page = """{"entries":[$login]}"""
        val link = Link(page, page, """{"reviewId":"$id","revoked":true}""").apply { methods = setOf(PERSONAL_DEVICES) }
        val reader = PersonalDevices(link)
        val old = reader.load().single()
        val current = reader.load().single()
        assertThat(runCatching { reader.decide(DeviceDecision(old, DeviceAction.Revoke)) }.isFailure).isTrue()
        reader.decide(DeviceDecision(current, DeviceAction.Revoke))
        assertThat(runCatching { reader.decide(DeviceDecision(current, DeviceAction.Revoke)) }.isFailure).isTrue()
        val expected = """{"operation":"revoke","reviewId":"$id"}"""
        assertThat(link.sent.last()).isEqualTo(PERSONAL_DEVICES to Json.parseToJsonElement(expected))
        assertThat(link.sent).hasSize(3)
    }

    @Test
    fun unconfirmedFirstLoginCanBeRevokedButNeverConfirmsChat() = runTest {
        val issued = login.replaceFirst("{", """{"firstLoginPending":true,""")
        val page = """{"entries":[$issued]}"""
        val link = Link(page, """{"reviewId":"$id","revoked":true}""").apply { methods = setOf(PERSONAL_DEVICES) }
        val devices = PersonalDevices(link)
        val row = devices.load().single()
        assertThat(row.firstLoginPending).isTrue()
        assertThat(runCatching { devices.decide(DeviceDecision(row, DeviceAction.ConfirmChat)) }.isFailure).isTrue()
        devices.decide(DeviceDecision(row, DeviceAction.Revoke))
        assertThat(link.sent).hasSize(2)
        for (invalid in listOf(
            page.replace("activated", "approved"),
            page.replace("true", "false"),
            page.replace("true", "\"true\""),
            page.replace("true", """true,"assignmentChanged":true,"confirmChatRole":"helper""""),
        )) {
            val reader = PersonalDevices(Link(invalid).apply { methods = setOf(PERSONAL_DEVICES) })
            assertThat(runCatching { reader.load() }.isFailure).isTrue()
        }
    }

    @Test
    fun onlyAnActivatedDeviceCanReportAChangedGrantAndStillBeRevoked() = runTest {
        val changed = login.replaceFirst("{", """{"assignmentChanged":true,""")
        val response = """{"entries":[$changed]}"""
        val link = Link(response, """{"reviewId":"$id","revoked":true}""").apply { methods = setOf(PERSONAL_DEVICES) }
        val devices = PersonalDevices(link)
        val grant = devices.load().single()
        assertThat(grant.assignmentChanged).isTrue()
        assertThat(grant.agent).isEqualTo("main")
        devices.decide(DeviceDecision(grant, DeviceAction.Revoke))
        for (invalid in listOf(
            response.replace("activated", "approved"),
            response.replace("true", "false"),
            response.replace("true", "\"true\""),
            response.replace("assignmentChanged", "unknown"),
        )) {
            val reader = PersonalDevices(Link(invalid).apply { methods = setOf(PERSONAL_DEVICES) })
            assertThat(runCatching { reader.load() }.isFailure).isTrue()
        }
    }

    @Test
    fun personalPairingDecisionsBindOneActiveDeviceAndValidateTheExactReceipt() = runTest {
        val entry = login.replaceFirst("{", """{"pairingRequestedUntil":1234567890123,""")
        val page = """{"entries":[$entry]}"""
        for (action in listOf(DeviceAction.AllowPairing, DeviceAction.DenyPairing)) {
            val approve = action == DeviceAction.AllowPairing
            for (ack in listOf(true, false)) {
                val link = Link(page, """{"reviewId":"$id","approved":$ack}""").apply { methods = setOf(PERSONAL_DEVICES) }
                val devices = PersonalDevices(link)
                val row = devices.load().single()
                assertThat(row.pairingRequestedUntil).isEqualTo(1234567890123L)
                val decision = DeviceDecision(row, action)
                assertThat(runCatching { devices.decide(decision) }.isSuccess).isEqualTo(ack == approve)
                assertThat(runCatching { devices.decide(decision) }.isFailure).isTrue()
                val expected = """{"operation":"decidePairing","reviewId":"$id","approve":$approve}"""
                assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement(expected))
                assertThat(link.sent).hasSize(2)
            }
        }
        val noRequest = Link("""{"entries":[$login]}""").apply { methods = setOf(PERSONAL_DEVICES) }
        val devices = PersonalDevices(noRequest)
        val invalid = DeviceDecision(devices.load().single(), DeviceAction.AllowPairing)
        assertThat(runCatching { devices.decide(invalid) }.isFailure).isTrue()
        assertThat(noRequest.sent).hasSize(1)
        for (malformed in listOf(
            page.replace("1234567890123", "-1"),
            page.replace("1234567890123", "\"1234567890123\""),
            page.replace("activated", "approved"),
            page.replace("1234567890123", """1,"assignmentChanged":true"""),
            page.replace("1234567890123", """1,"firstLoginPending":true"""),
            page.replace("operator.read", """operator.read","operator.pairing.personal"""),
        )) {
            val reader = PersonalDevices(Link(malformed).apply { methods = setOf(PERSONAL_DEVICES) })
            assertThat(runCatching { reader.load() }.isFailure).isTrue()
        }
    }

    @Test
    fun narrowerRoleRequiresExplicitConsentAndCannotAddAnyDeviceRights() = runTest {
        val entry = login.replaceFirst("{", """{"assignmentChanged":true,"confirmChatRole":"reader","limitedScopes":["operator.read"],""")
            .replace(""""scopes":["operator.read"]""", """"scopes":["operator.read","operator.pairing.personal"]""")
        val page = """{"entries":[$entry]}"""
        val link = Link(page, """{"reviewId":"$id","confirmed":true}""").apply { methods = setOf(PERSONAL_DEVICES) }
        val reader = PersonalDevices(link)
        val row = reader.load().single()
        assertThat(row.limitedScopes).isEqualTo(listOf("operator.read"))
        reader.decide(DeviceDecision(row, DeviceAction.ConfirmChat))
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"confirmChat","reviewId":"$id","limited":true}"""))
        val activePage = page.replace(""""assignmentChanged":true,"confirmChatRole":"reader",""", "")
        val active = PersonalDevices(Link(activePage, """{"reviewId":"$id","revoked":true}""").apply { methods = setOf(PERSONAL_DEVICES) })
        val current = active.load().single()
        assertThat(current.confirmChatRole).isNull()
        active.decide(DeviceDecision(current, DeviceAction.Revoke))
        for (invalid in listOf(
            page.replace("activated", "approved"),
            page.replace(""""confirmChatRole":"reader",""", ""),
            page.replaceFirst("operator.read", "operator.admin"),
            page.replaceFirst("operator.read", """operator.read","operator.pairing.personal"""),
            page.replace("operator.pairing.personal", "operator.read"),
        )) {
            val invalidReader = PersonalDevices(Link(invalid).apply { methods = setOf(PERSONAL_DEVICES) })
            assertThat(runCatching { invalidReader.load() }.isFailure).isTrue()
        }
    }

    @Test
    fun agentChangeRequiresExplicitSourceAndTargetOnThisDevice() = runTest {
        val entry = login.replaceFirst("{", """{"assignmentChanged":true,"confirmChatRole":"alternate","confirmAgentId":"another",""")
        val page = """{"entries":[$entry]}"""
        val link = Link(page, """{"reviewId":"$id","confirmed":true}""").apply { methods = setOf(PERSONAL_DEVICES) }
        val reader = PersonalDevices(link)
        val row = reader.load().single()
        assertThat(row.confirmAgentId).isEqualTo("another")
        assertThat(runCatching { reader.decide(DeviceDecision(row, DeviceAction.ConfirmChat)) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(1)
        val decision = DeviceDecision(row, DeviceAction.ConfirmAgent)
        reader.decide(decision)
        assertThat(runCatching { reader.decide(decision) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(2)
        assertThat(link.sent.last().second).isEqualTo(
            Json.parseToJsonElement("""{"operation":"confirmAgent","reviewId":"$id","fromAgentId":"main","agentId":"another"}""")
        )
        for (invalid in listOf(
            page.replace("another", "main"),
            page.replace(""""confirmChatRole":"alternate",""", ""),
            page.replace(""""assignmentChanged":true,""", ""),
            page.replace("activated", "approved"),
            page.replaceFirst("{", """{"unknown":true,"""),
        )) {
            val service = PersonalDevices(Link(invalid).apply { methods = setOf(PERSONAL_DEVICES) })
            assertThat(runCatching { service.load() }.isFailure).isTrue()
        }
    }

    @Test
    fun onlyAReviewedRoleChangeCanConfirmChatWithoutChangingDeviceRights() = runTest {
        val entry = login.replaceFirst("{", """{"assignmentChanged":true,"confirmChatRole":"helper",""")
        val page = """{"entries":[$entry]}"""
        val link = Link(page, """{"reviewId":"$id","confirmed":true}""").apply { methods = setOf(PERSONAL_DEVICES) }
        val reader = PersonalDevices(link)
        val row = reader.load().single()
        assertThat(row.confirmChatRole).isEqualTo("helper")
        val decision = DeviceDecision(row, DeviceAction.ConfirmChat)
        reader.decide(decision)
        assertThat(runCatching { reader.decide(decision) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(2)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"confirmChat","reviewId":"$id"}"""))
        for (invalid in listOf(
            page.replace("activated", "approved"),
            page.replace("helper", "member"),
            page.replace(""""assignmentChanged":true,""", ""),
        )) {
            val service = PersonalDevices(Link(invalid).apply { methods = setOf(PERSONAL_DEVICES) })
            assertThat(runCatching { service.load() }.isFailure).isTrue()
        }
        val normal = Link("""{"entries":[$login]}""").apply { methods = setOf(PERSONAL_DEVICES) }
        val other = PersonalDevices(normal)
        val wrong = DeviceDecision(other.load().single(), DeviceAction.ConfirmChat)
        assertThat(runCatching { other.decide(wrong) }.isFailure).isTrue()
        assertThat(normal.sent).hasSize(1)
    }

    @Test
    fun personalDevicesRejectMalformedPagesAndNeverRepeatAWrittenRequest() = runTest {
        for (page in listOf(
            """{"entries":[$login,$login]}""",
            """{"entries":[$login],"next":"$request"}""",
            """{"entries":[$login]}""".replace("activated", "unknown"),
            """{"entries":[$login]}""".replace("operator.read", "operator.admin"),
            """{"entries":[$login]}""".replace(key, "unknown"),
        )) {
            val reader = PersonalDevices(Link(page).apply { methods = setOf(PERSONAL_DEVICES) })
            assertThat(runCatching { reader.load() }.isFailure).isTrue()
        }
        val second = login.replace(id, request).replace(key, "b".repeat(64)).replace("activated", "approved")
        val link = Link("""{"entries":[$login],"next":"$id"}""", """{"entries":[$second]}""").apply { methods = setOf(PERSONAL_DEVICES) }
        val reader = PersonalDevices(link)
        val rows = reader.load()
        assertThat(rows.map { it.activated }).containsExactly(true, false).inOrder()
        repeat(2) { assertThat(runCatching { reader.decide(DeviceDecision(rows.last(), DeviceAction.Revoke)) }.isFailure).isTrue() }
        assertThat(link.sent).hasSize(3)
    }

    @Test
    fun personalPairingNeedsExplicitReviewOfTheSameGrantOnBothPhones() = runTest {
        val scope = "operator.pairing.personal"
        assertThat(scopeLabel(scope)).isEqualTo(R.string.screen_management_personal_pairing)
        val offer = PersonalOffer(id, listOf(scope, "operator.read"), 600010)
        val proposal = applicant.replace("operator.questions", scope)
        for (pair in listOf(false, true)) {
            val scopes = if (pair) offer.scopes else listOf("operator.read")
            val result = if (pair) receipt.replace("\"operator.read\"", "\"$scope\",\"operator.read\"") else receipt
            val link = Link("""{"entries":[$proposal]}""", result)
            val review = EnrollmentReview(link)
            val row = review.load().single()
            assertThat(row.scopes).isEqualTo(offer.scopes)
            assertThat(review.decide(row, EnrollmentDecision.Approve(scopes.toSet()))).isEqualTo(EnrollmentResult.Approved)
            val approvedScopes = link.sent.last().second.getValue("approvedScopes")
            val status = Json.parseToJsonElement(result.dropLast(1) + ""","expiresAtMs":600010}""") as JsonObject
            assertThat(approvedScopes).isEqualTo(status.getValue("approvedScopes"))
            assertThat(PersonalReceipt.read(status, offer, true, key).granted).isEqualTo(scopes)
            if (pair) {
                val readOnly = offer.copy(scopes = listOf("operator.read"))
                assertThat(runCatching { PersonalReceipt.read(status, readOnly, true, key) }.isFailure).isTrue()
            }
        }
        val link = Link("""{"entries":[$applicant]}""")
        val review = EnrollmentReview(link)
        val row = review.load().single()
        assertThat(runCatching { review.decide(row, EnrollmentDecision.Approve(offer.scopes.toSet())) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(1)
    }

    @Test
    fun narrowedApprovalIsBoundToOneReview() = runTest {
        val link = Link("""{"entries":[$applicant]}""", receipt)
        val review = EnrollmentReview(link)
        val row = review.load().single()
        assertThat(runCatching { review.decide(row.copy(), approve) }.isFailure).isTrue()
        review.decide(row, approve)
        val params = """{"requestId":"$request","approve":true,"approvedScopes":["operator.read"]}"""
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement(params))
        assertThat(runCatching { review.decide(row, approve) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(2)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun onlyACompleteReviewIsCheckedWhileWaitingForInput() = runTest {
        val link = Link("""{"entries":[$applicant]}""", """{"current":true}""", receipt)
        val review = EnrollmentReview(link)
        val choice = CompletableDeferred<EnrollmentDecision>()
        assertThat(runCatching { review.awaitCurrent(choice) }.isFailure).isTrue()
        val row = review.load().single()
        val pending = async { review.awaitCurrent(choice) }
        testScheduler.runCurrent()
        assertThat(link.sent).hasSize(1)
        testScheduler.advanceTimeBy(30_001L)
        assertThat(link.sent).hasSize(2)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"checkOnly":true}"""))
        choice.complete(approve)
        assertThat(review.decide(row, checkNotNull(pending.await()))).isEqualTo(EnrollmentResult.Approved)
        testScheduler.advanceUntilIdle()
        assertThat(link.sent).hasSize(3)
    }

    @Test
    fun initiallyEmptyInboxSeesChangeButRequiresExplicitReloadBeforeReview() = runTest {
        val link = Link("""{"entries":[]}""", """{"current":true}""", """{"current":false}""", """{"entries":[$applicant]}""")
        val review = EnrollmentReview(link)
        assertThat(review.load()).isEmpty()
        assertThat(review.awaitCurrent(CompletableDeferred<Unit>())).isNull()
        assertThat(link.sent).hasSize(3)
        for ((method, params) in link.sent.drop(1)) {
            assertThat(method).isEqualTo("users.enrollment.list")
            assertThat(params).isEqualTo(Json.parseToJsonElement("""{"checkOnly":true}"""))
        }
        assertThat(runCatching { review.awaitCurrent(CompletableDeferred<Unit>()) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(3)
        assertThat(review.canResolve(review.load().single())).isTrue()
        assertThat(link.sent).hasSize(4)
    }

    @Test
    fun emptyInboxCannotKeepPreviousActionsOrPollAfterLeaving() = runTest {
        val link = Link("""{"entries":[$applicant]}""", """{"entries":[]}""", """{"entries":[],"next":"$id"}""")
        val review = EnrollmentReview(link)
        val old = review.load().single()
        assertThat(review.load()).isEmpty()
        assertThat(review.canResolve(old)).isFalse()
        assertThat(runCatching { review.decide(old, approve) }.isFailure).isTrue()
        val exit = CompletableDeferred<Unit>().apply { complete(Unit) }
        assertThat(review.awaitCurrent(exit)).isEqualTo(Unit)
        testScheduler.advanceUntilIdle()
        assertThat(link.sent).hasSize(2)
        assertThat(runCatching { review.load() }.isFailure).isTrue()
        assertThat(runCatching { review.awaitCurrent(exit) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(3)
    }

    @Test
    fun changeDuringConfirmationDiscardsTheTapWithoutSendingAnyDecision() = runTest {
        val loaded = Link("""{"entries":[$applicant]}""")
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonElement>()
        val session = object : AssistantOperatorSession by loaded {
            override suspend fun request(method: String, parameters: JsonObject): JsonElement {
                if (parameters.containsKey("checkOnly")) {
                    check(method == "users.enrollment.list")
                    entered.complete(Unit)
                    return reply.await()
                }
                return loaded.request(method, parameters)
            }
        }
        val review = EnrollmentReview(session)
        val row = review.load().single()
        val choice = CompletableDeferred<EnrollmentDecision>()
        val waiting = async { review.awaitCurrent(choice) }
        entered.await()
        choice.complete(approve)
        reply.complete(Json.parseToJsonElement("""{"current":false}"""))
        assertThat(waiting.await()).isNull()
        assertThat(review.canResolve(row)).isFalse()
        assertThat(runCatching { review.decide(row, approve) }.isFailure).isTrue()
        assertThat(loaded.sent).hasSize(1)
    }

    @Test
    fun interruptedOrAmbiguousChecksInvalidateTheReview() = runTest {
        for (result in listOf("{}", """{"current":"true"}""", """{"current":true,"other":true}""", "invalid")) {
            val link = Link("""{"entries":[$applicant]}""", result)
            val review = EnrollmentReview(link)
            val row = review.load().single()
            assertThat(runCatching { review.awaitCurrent(CompletableDeferred<Unit>()) }.isFailure).isTrue()
            assertThat(review.canResolve(row)).isFalse()
            assertThat(link.sent).hasSize(2)
        }
        val link = Link("""{"entries":[$applicant]}""")
        val review = EnrollmentReview(link)
        val row = review.load().single()
        val waiting = async { review.awaitCurrent(CompletableDeferred<Unit>()) }
        testScheduler.runCurrent()
        waiting.cancel()
        waiting.join()
        assertThat(review.canResolve(row)).isFalse()
        assertThat(link.sent).hasSize(1)
    }

    @Test
    fun interruptedInboxDoesNotAllowOldDecisionsOrResumeOnAnotherPage() = runTest {
        val page = """{"entries":[$applicant]}"""
        val link = Link(
            page,
            """{"entries":[$invite],"next":"$id"}""",
            """{}""",
            page,
            receipt,
        )
        val review = EnrollmentReview(link)
        val before = review.load().single()
        assertThat(review.canResolve(before)).isTrue()
        assertThat(runCatching { review.load() }.isFailure).isTrue()
        assertThat(review.canResolve(before)).isFalse()
        assertThat(runCatching { review.decide(before, approve) }.isFailure).isTrue()
        assertThat(link.sent.map { it.first }.distinct()).containsExactly("users.enrollment.list")
        assertThat(link.sent).hasSize(3)
        val current = review.load().single()
        assertThat(link.sent.last().second).isEqualTo(JsonObject(emptyMap()))
        assertThat(review.canResolve(before)).isFalse()
        assertThat(review.canResolve(current)).isTrue()
        assertThat(review.decide(current, approve)).isEqualTo(EnrollmentResult.Approved)
        assertThat(review.canResolve(current)).isFalse()
        assertThat(link.sent.count { it.first == "users.enrollment.decide" }).isEqualTo(1)
    }

    @Test
    fun staleOrMisleadingPagesNeverOfferDecisions() = runTest {
        val malformed = listOf(
            applicant.replace("operator.questions", "operator.admin"),
            applicant.replace("operator.questions", "operator.read"),
            applicant.replace("phone", "ph\u202Eone"),
            applicant.replace("peerDeviceId", "unknown"),
            applicant.replace("requestId", "unknown"),
            applicant.replace(id, "invalid"),
            applicant.replace(key, "short"),
        )
        for (invalid in malformed) {
            val review = EnrollmentReview(Link("""{"entries":[$invalid]}"""))
            assertThat(runCatching { review.load() }.isFailure).isTrue()
        }
        val link = Link("""{"entries":[$invite],"next":"$id"}""", """{"entries":[$invite]}""")
        assertThat(runCatching { EnrollmentReview(link).load() }.isFailure).isTrue()
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"after":"$id"}"""))
    }

    @Test
    fun noEscalationNoReplayAndNoFalseReceipt() = runTest {
        for (response in listOf(receipt.replace(request, id), receipt.replace("operator.read", "operator.admin"), "{}")) {
            val link = Link("""{"entries":[$applicant]}""", response)
            val review = EnrollmentReview(link)
            val row = review.load().single()
            repeat(2) { assertThat(runCatching { review.decide(row, approve) }.isFailure).isTrue() }
            assertThat(link.sent).hasSize(2)
        }
        for (scopes in listOf(setOf("operator.questions"), setOf("operator.read", "operator.approvals"))) {
            val link = Link("""{"entries":[$applicant]}""")
            val review = EnrollmentReview(link)
            val row = review.load().single()
            assertThat(runCatching { review.decide(row, EnrollmentDecision.Approve(scopes)) }.isFailure).isTrue()
            assertThat(link.sent).hasSize(1)
        }
    }

    @Test
    fun revokePendingInvitationOrRejectApplicationWithoutGrant() = runTest {
        val second = applicant.replace(id, "16e16f4a-32ed-4e31-b112-601521f1fb71")
        val link = Link(
            """{"entries":[$invite],"next":"$id"}""",
            """{"entries":[$second]}""",
            """{"requestId":"$request","status":"rejected"}""",
        )
        val review = EnrollmentReview(link)
        val rows = review.load()
        assertThat(rows).hasSize(2)
        assertThat(review.decide(rows.last(), EnrollmentDecision.Reject)).isEqualTo(EnrollmentResult.Rejected)
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"requestId":"$request","approve":false}"""))
        val other = Link("""{"entries":[$invite]}""", """{"revoked":true}""")
        val pending = EnrollmentReview(other)
        assertThat(pending.decide(pending.load().single(), EnrollmentDecision.Revoke)).isEqualTo(EnrollmentResult.Withdrawn)
        assertThat(other.sent.last().first).isEqualTo("users.enrollment.revoke")
        assertThat(other.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"id":"$id"}"""))
    }

    private val unused = """
        {"id":"$id","profileId":"$request","role":"member","expiresAtMs":1234567890123,
        "identity":{"channelId":"matrix","accountId":"default","senderId":"@member:example.org"},
        "scopes":["operator.read"],"assignment":{"displayName":"Test User","agentId":"main"},
        "discardReviewId":"46e16f4a-32ed-4e31-b112-601521f1fb77"}
    """.trimIndent()

    @Test
    fun discardRequiresExactReviewAndAcknowledgementAndNeverRetries() = runTest {
        val ok = """{"revoked":true,"discardedProfileId":"$request","reviewId":"46e16f4a-32ed-4e31-b112-601521f1fb77"}"""
        for (result in listOf(ok, ok.replace(request, id), ok.replace("fb77", "fb76"), """{"revoked":true}""", null)) {
            val page = """{"entries":[$unused]}"""
            val link = if (result == null) Link(page) else Link(page, result)
            val review = EnrollmentReview(link)
            val row = review.load().single()
            assertThat(runCatching { review.decide(row, EnrollmentDecision.Discard) }.isSuccess).isEqualTo(result == ok)
            assertThat(link.sent.last().first).isEqualTo("users.enrollment.revoke")
            assertThat(link.sent.last().second).isEqualTo(
                Json.parseToJsonElement("""{"id":"$id","discard":{"profileId":"$request","reviewId":"46e16f4a-32ed-4e31-b112-601521f1fb77"}}""")
            )
            assertThat(runCatching { review.decide(row, EnrollmentDecision.Discard) }.isFailure).isTrue()
            assertThat(link.sent).hasSize(2)
        }
    }

    @Test
    fun discardRejectsExistingOrClaimedRowsAndWithdrawalNeverIncludesDiscard() = runTest {
        val fresh = Link("""{"entries":[$unused]}""", """{"revoked":true}""")
        val page = EnrollmentReview(fresh)
        page.decide(page.load().single(), EnrollmentDecision.Revoke)
        assertThat(fresh.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"id":"$id"}"""))
        val claimed = unused.dropLast(1) + ""","requestId":"$request","peerDeviceId":"phone","operatorId":"$key"}"""
        for (entry in listOf(invite, applicant, claimed, unused.replace("fb77", "bad"))) {
            val link = Link("""{"entries":[$entry]}""")
            val review = EnrollmentReview(link)
            assertThat(runCatching { review.decide(review.load().single(), EnrollmentDecision.Discard) }.isFailure).isTrue()
            assertThat(link.sent).hasSize(1)
        }
    }

    private val option = """{"role":"member","agentId":"main","scopes":["operator.read"]}"""
    private val options = """{"entries":[$option]}"""

    private fun issuing(vararg pages: String) = Link(*pages).apply {
        methods = setOf("users.enrollment.options", "users.enrollment.invite")
    }

    @Test
    fun warnsForBothPersonalRolesButLeavesOtherAgentsAndVerifiedSetupsAlone() = runTest {
        val primary = option.replace("main", agent).replace("member", agent)
            .replace("operator.read", """operator.pairing.personal","operator.read""")
        val reader = option.replace("main", agent).replace("member", "$agent-read")
        val unrelated = option.replace("member", "Sky")
        val choices = """{"entries":[$primary,$unrelated,$reader]}"""
        val response = """{"id":"$id","profileId":"profile","expiresAtMs":1234567890123}"""
        for ((status, warning) in listOf(
            "unconfirmed" to R.string.member_setup_unconfirmed,
            "check_config" to R.string.member_setup_changed,
            "configured" to null,
        )) {
            val receipt = last(status).replace("operator.read", """operator.pairing.personal","operator.read""")
            val link = issuing(choices, receipt, receipt, response).apply { methods += PERSONAL_AGENT }
            val issuer = MemberInvitation(link)
            val roles = issuer.options()
            val form = MemberForm(issuer.account, roles, lastSetup = issuer.lastSetup)
            assertThat(roles.map(form::setupWarning)).isEqualTo(listOf(warning, null, warning))
            assertThat(link.sent.map { it.first }).isEqualTo(listOf(MemberInvitation.OPTIONS, PERSONAL_AGENT))
            val draft = MemberDraft("Example", "@member:example.org", roles.last())
            var submitted = false
            val row = issuer.issue(draft) { submitted = true }
            assertThat(submitted).isTrue()
            assertThat(row.role).isEqualTo("$agent-read")
            assertThat(link.sent.map { it.first }).isEqualTo(listOf(MemberInvitation.OPTIONS, PERSONAL_AGENT, PERSONAL_AGENT, MemberInvitation.INVITE))
            assertThat(link.sent[2].second.toString()).isEqualTo("""{"operation":"status"}""")
        }
    }

    @Test
    fun changedSetupStopsBeforeWritingAndCannotBeRetried() = runTest {
        val choices = options.replace("main", agent)
        val none = """{"status":"none"}"""
        for ((first, second) in listOf(
            last("configured") to last("check_config"),
            last("unconfirmed") to last("configured"),
            none to last("unconfirmed"),
            last("configured") to none,
            last("unconfirmed") to last("unconfirmed").replace(agent, "personal-" + "f".repeat(32)),
        )) {
            val link = issuing(choices, first, second).apply { methods += PERSONAL_AGENT }
            val service = MemberInvitation(link)
            val draft = MemberDraft("Example", "@member:example.org", service.options().single())
            var submitted = false
            val failure = runCatching { service.issue(draft) { submitted = true } }.exceptionOrNull()
            assertThat(failure).isInstanceOf(MemberInvitation.SetupChanged::class.java)
            assertThat(submitted).isFalse()
            assertThat(runCatching { service.issue(draft) }.isFailure).isTrue()
            assertThat(link.sent.map { it.first }).isEqualTo(listOf(MemberInvitation.OPTIONS, PERSONAL_AGENT, PERSONAL_AGENT))
        }
    }

    @Test
    fun keepsManualInvitationsIndependentOfOtherAgentsAndUnadvertisedMethods() = runTest {
        val choices = options.replace("main", agent)
        val response = """{"id":"$id","profileId":"profile","expiresAtMs":1234567890123}"""
        val plain = issuing(options, response).apply { methods += PERSONAL_AGENT }
        val limited = issuing(choices, response)
        for (link in listOf(plain, limited)) {
            val service = MemberInvitation(link)
            val role = service.options().single()
            assertThat(service.lastSetup).isNull()
            service.issue(MemberDraft("Example", "@member:example.org", role))
            assertThat(link.sent.map { it.first }).isEqualTo(listOf(MemberInvitation.OPTIONS, MemberInvitation.INVITE))
        }
        val link = issuing(choices, last("unconfirmed"), options, response).apply { methods += PERSONAL_AGENT }
        val service = MemberInvitation(link)
        service.options()
        assertThat(service.lastSetup).isNotNull()
        val role = service.options().single()
        assertThat(service.lastSetup).isNull()
        service.issue(MemberDraft("Example", "@member:example.org", role))
        assertThat(link.sent.last().first).isEqualTo(MemberInvitation.INVITE)
    }

    @Test
    fun checksTheSameSetupForExistingMembersAndStopsWhenReadAccessIsLost() = runTest {
        val choice = option.replace("main", agent).dropLast(1) + ""","profileId":"member","displayName":"Example","reviewId":"$id"}"""
        val link = issuing("""{"entries":[$choice]}""", last("check_config")).apply { methods += PERSONAL_AGENT }
        val service = MemberInvitation(link)
        val role = service.options(existing = true).single()
        val form = MemberForm(service.account, listOf(role), selectedMember = role, lastSetup = service.lastSetup)
        assertThat(form.setupWarning(role)).isEqualTo(R.string.member_setup_changed)
        link.methods -= PERSONAL_AGENT
        assertThat(runCatching { service.issue(MemberDraft("Example", "@member:example.org", role)) }.isFailure).isTrue()
        assertThat(link.sent.map { it.first }).isEqualTo(listOf(MemberInvitation.OPTIONS, PERSONAL_AGENT))
    }

    @Test
    fun createsOnlyTheReviewedRoleOnThisAccountAndDoesNotReplay() = runTest {
        val link = issuing(options, """{"id":"$id","profileId":"profile","expiresAtMs":1234567890123}""")
        val issuer = MemberInvitation(link)
        val role = issuer.options().single()
        val draft = MemberDraft("Test Person", "@member:example.org", role)
        assertThat(runCatching { issuer.issue(draft.copy(role = role.copy())) }.isFailure).isTrue()
        assertThat(runCatching { issuer.issue(draft.copy(sender = "no host")) }.isFailure).isTrue()
        assertThat(issuer.issue(draft).assignment).isEqualTo(EnrollmentRow.Assignment("Test Person", "main"))
        val expected = """
            {"identity":{"channelId":"matrix","accountId":"default","senderId":"@member:example.org"},
             "newProfile":{"displayName":"Test Person","role":"member","agentId":"main"},"scopes":["operator.read"]}
        """.trimIndent()
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement(expected))
        assertThat(runCatching { issuer.issue(draft) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(2)
    }

    @Test
    fun rejectsUntrustedRolePagesAndChangedGatewayAccounts() = runTest {
        for (page in listOf(
            options.replace("operator.read", "operator.admin"),
            options.replace("main", "ma\u202Ein"),
            options.replace(option, "$option,$option"),
            options.replace(option, option.dropLast(1) + ""","additional":true}"""),
        )) {
            assertThat(runCatching { MemberInvitation(issuing(page)).options() }.isFailure).isTrue()
        }
        val link = issuing(options)
        val issuer = MemberInvitation(link)
        val draft = MemberDraft("Test", "@member:example.org", issuer.options().single())
        link.channelAccountId = "other"
        assertThat(runCatching { issuer.issue(draft) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(1)
    }

    @Test
    fun doesNotRepeatCreationAfterLossOfResponse() = runTest {
        val link = issuing(options)
        val issuer = MemberInvitation(link)
        val draft = MemberDraft("Test", "@member:example.org", issuer.options().single())
        repeat(2) { assertThat(runCatching { issuer.issue(draft) }.isFailure).isTrue() }
        assertThat(link.sent).hasSize(2)
    }

    @Test
    fun presentsTheAssignmentFromTheReviewedInvitation() = runTest {
        val row = invite.replace("null", "\"member\"").dropLast(1) +
            ""","assignment":{"agentId":"main","displayName":"Test Person"}}"""
        val entry = EnrollmentReview(Link("""{"entries":[$row]}""")).load().single()
        assertThat(entry.assignment).isEqualTo(EnrollmentRow.Assignment("Test Person", "main"))
    }

    private fun profilePage(profile: String, review: String, next: Boolean = false): String {
        val fields = """"profileId":"$profile","displayName":"Test Person","reviewId":"$review"}"""
        val entry = option.dropLast(1) + "," + fields
        val cursor = if (next) ""","next":"$profile"""" else ""
        return """{"entries":[$entry]$cursor}"""
    }

    @Test
    fun invitesOnlyTheSelectedExistingProfileAcrossPagesWithIdenticalNamesAndRoles() = runTest {
        val link = issuing(
            profilePage("first", id, true), profilePage("second", request),
            """{"id":"$id","profileId":"second","expiresAtMs":1234567890123}""",
        )
        val issuer = MemberInvitation(link)
        val choices = issuer.options(existing = true)
        assertThat(link.sent[0].second).isEqualTo(Json.parseToJsonElement("""{"existing":true}"""))
        assertThat(link.sent[1].second).isEqualTo(Json.parseToJsonElement("""{"existing":true,"after":"first"}"""))
        val draft = MemberDraft("Test Person", "@member:example.org", choices[1])
        assertThat(runCatching { issuer.issue(draft.copy(name = "Other")) }.isFailure).isTrue()
        assertThat(issuer.issue(draft).profile).isEqualTo("second")
        val expected = """
            {"identity":{"channelId":"matrix","accountId":"default","senderId":"@member:example.org"},
             "existingProfile":{"profileId":"second","reviewId":"$request"},"scopes":["operator.read"]}
        """.trimIndent()
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement(expected))
        assertThat(runCatching { issuer.issue(draft) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(3)
    }

    @Test
    fun existingOffersCannotFallBackToCreationOrAcceptAnotherProfileInTheReceipt() = runTest {
        val page = profilePage("first", id)
        for (invalid in listOf(options, page.replace(id, "invalid"), page.replace("operator.read", "operator.admin"))) {
            assertThat(runCatching { MemberInvitation(issuing(invalid)).options(existing = true) }.isFailure).isTrue()
        }
        val link = issuing(page, """{"id":"$id","profileId":"other","expiresAtMs":1234567890123}""")
        val issuer = MemberInvitation(link)
        val draft = MemberDraft("Test Person", "@member:example.org", issuer.options(existing = true).single())
        repeat(2) { assertThat(runCatching { issuer.issue(draft) }.isFailure).isTrue() }
        assertThat(link.sent).hasSize(2)
    }

    private val offeredRoom = invite.replace("null", "\"member\"").dropLast(1) +
        ""","assignment":{"agentId":"main","displayName":"Test Person"},"room":{"reviewId":"$request","conversationId":"!a:example.org"}}"""

    private fun roomLink(row: String, result: String) = Link("""{"entries":[$row]}""", result).apply {
        methods = methods + "users.enrollment.join"
    }

    private val comparison = """{"peerDeviceId":"NEW","numbers":[1000,4545,9191],"symbols":["🐶","🐱","🦁","🐎","🦄","🐷","🐘"]}"""
    private fun comparisonLink(values: String, supported: Boolean = true) =
        roomLink(offeredRoom.dropLast(2) + ""","comparison":$values}}""", """{"id":"$id","reviewId":"$request","submitted":true}""").apply {
            if (supported) methods = methods + "users.enrollment.verify"
        }

    @Test
    fun refreshingAComparisonInvalidatesThePreviousChoiceWithoutSending() = runTest {
        val page = """{"entries":[""" + offeredRoom.dropLast(2) + ""","comparison":$comparison}}]}"""
        val link = Link(page, page).apply { methods = methods + "users.enrollment.verify" }
        val reader = EnrollmentReview(link)
        val old = reader.load().single()
        reader.load()
        assertThat(runCatching { reader.decide(old, EnrollmentDecision.Compare(true)) }.isFailure).isTrue()
        assertThat(link.sent.map { it.first }).containsExactly("users.enrollment.list", "users.enrollment.list")
    }

    @Test
    fun sendsOnlyOneBoundDecisionWithoutEchoingTheComparison() = runTest {
        for (match in listOf(true, false)) {
            val link = comparisonLink(comparison)
            val review = EnrollmentReview(link)
            val row = review.load().single()
            val values = requireNotNull(row.room?.comparison)
            assertThat(values.device).isEqualTo("NEW")
            assertThat(values.numbers).containsExactly("1000", "4545", "9191").inOrder()
            assertThat(values.symbols).hasSize(7)
            assertThat(review.decide(row, EnrollmentDecision.Compare(match)))
                .isEqualTo(if (match) EnrollmentResult.Pending else EnrollmentResult.Mismatch)
            assertThat(link.sent.last().first).isEqualTo("users.enrollment.verify")
            assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"id":"$id","reviewId":"$request","matches":$match}"""))
            assertThat(runCatching { review.decide(row, EnrollmentDecision.Compare(!match)) }.isFailure).isTrue()
            assertThat(link.sent).hasSize(2)
        }
    }

    @Test
    fun onlyAConfirmedMatchMayReportVerificationComplete() = runTest {
        suspend fun submit(status: String, matches: Boolean = true): EnrollmentResult {
            val offer = offeredRoom.dropLast(2) + ""","comparison":$comparison}}"""
            val receipt = """{"id":"$id","reviewId":"$request","submitted":true,"verification":$status}"""
            val link = roomLink(offer, receipt).apply { methods = methods + "users.enrollment.verify" }
            val review = EnrollmentReview(link)
            return review.decide(review.load().single(), EnrollmentDecision.Compare(matches))
        }
        assertThat(submit("\"complete\"")).isEqualTo(EnrollmentResult.Verified)
        assertThat(submit("\"failed\"")).isEqualTo(EnrollmentResult.Failed)
        assertThat(runCatching { submit("\"complete\"", false) }.isFailure).isTrue()
        for (invalid in listOf("true", "null", "\"unknown\"")) {
            assertThat(runCatching { submit(invalid) }.isFailure).isTrue()
        }
    }

    @Test
    fun neverInterchangesJoiningAndVerifyingOrShowsInvalidComparisons() = runTest {
        val missing = EnrollmentReview(comparisonLink(comparison, supported = false))
        assertThat(missing.load().single().room).isNull()
        val check = EnrollmentReview(comparisonLink(comparison))
        val row = check.load().single()
        assertThat(runCatching { check.decide(row, EnrollmentDecision.Join) }.isFailure).isTrue()
        val join = EnrollmentReview(roomLink(offeredRoom, "{}"))
        val plain = join.load().single()
        assertThat(runCatching { join.decide(plain, EnrollmentDecision.Compare(true)) }.isFailure).isTrue()
        for (invalid in listOf(
            comparison.replace("9191", "9192"), comparison.replace("4545,", ""), comparison.replace("NEW", "A B"),
            comparison.replace("🐱", "text"), comparison.replace("🐶", "\u202e"), """{"peerDeviceId":"NEW"}""",
            comparison.replace("1000", "\"1000\""), comparison.replace("🐶", "🐶🐶"),
        )) {
            assertThat(runCatching { EnrollmentReview(comparisonLink(invalid)).load() }.isFailure).isTrue()
        }
    }

    @Test
    fun roomOffersRespectTheSessionMethodsIndependentlyOfWithdrawal() = runTest {
        val link = comparisonLink(comparison).apply { methods = setOf("users.enrollment.list", "users.enrollment.verify") }
        val review = EnrollmentReview(link)
        val row = review.load().single()
        assertThat(review.canResolve(row)).isFalse()
        assertThat(row.room?.comparison).isNotNull()
        assertThat(review.decide(row, EnrollmentDecision.Compare(true))).isEqualTo(EnrollmentResult.Pending)
        assertThat(link.sent.map { it.first }).containsExactly("users.enrollment.list", "users.enrollment.verify").inOrder()

        val readOnly = comparisonLink(comparison).apply { methods = setOf("users.enrollment.list") }
        val reader = EnrollmentReview(readOnly)
        val hidden = reader.load().single()
        assertThat(reader.canResolve(hidden)).isFalse()
        assertThat(hidden.room).isNull()
        assertThat(runCatching { reader.decide(hidden, EnrollmentDecision.Revoke) }.isFailure).isTrue()
        assertThat(readOnly.sent).hasSize(1)
    }

    @Test
    fun acceptsOnlyTheReviewedChatWithoutDeviceApproval() = runTest {
        val link = roomLink(offeredRoom, """{"id":"$id","reviewId":"$request","submitted":true}""")
        val review = EnrollmentReview(link)
        val row = review.load().single()
        assertThat(row.room?.conversation).isEqualTo("!a:example.org")
        review.decide(row, EnrollmentDecision.Join)
        assertThat(link.sent.last().first).isEqualTo("users.enrollment.join")
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"id":"$id","reviewId":"$request"}"""))
        assertThat(runCatching { review.decide(row, EnrollmentDecision.Join) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(2)
    }

    @Test
    fun noImplicitJoinOrRetryAfterAnUncertainResult() = runTest {
        val unknown = Link("""{"entries":[$offeredRoom]}""")
        val limited = EnrollmentReview(unknown)
        val pending = limited.load().single()
        assertThat(pending.room).isNull()
        assertThat(runCatching { limited.decide(pending, EnrollmentDecision.Join) }.isFailure).isTrue()
        assertThat(unknown.sent).hasSize(1)
        val link = roomLink(offeredRoom, """{"id":"$id","reviewId":"$id","submitted":true}""")
        val review = EnrollmentReview(link)
        val row = review.load().single()
        repeat(2) { assertThat(runCatching { review.decide(row, EnrollmentDecision.Join) }.isFailure).isTrue() }
        assertThat(link.sent).hasSize(2)
    }

    @Test
    fun refusesAmbiguousOrUntrustedRoomDetails() = runTest {
        for (invalid in listOf(
            offeredRoom.replace("!a", "#alias"),
            offeredRoom.replace("!a", "!a\\u202E"),
            offeredRoom.replace(request, "invalid"),
            offeredRoom.replace("assignment", "other"),
            offeredRoom.dropLast(1) + ""","requestId":"$id","peerDeviceId":"phone","operatorId":"$key"}""",
        )) {
            assertThat(runCatching { EnrollmentReview(roomLink(invalid, "{}")).load() }.isFailure).isTrue()
        }
    }

    @Test
    fun onlyTheReviewedChoiceCanBeSubmittedAndCannotBeReplayed() = runTest {
        val first = """{"reviewId":"$id","conversationId":"!a:test"}"""
        val second = """{"reviewId":"$request","conversationId":"!b:test"}"""
        val page = """{"entries":[${assigned.dropLast(1)},"roomChoices":[$first,$second]}]}"""
        val link = Link(page, page, page, """{"id":"$id","reviewId":"$request","submitted":true}""")
        link.methods = link.methods + "users.enrollment.join"
        val reader = EnrollmentReview(link)
        val old = reader.load(invitation = issued).single()
        assertThat(old.room).isNull()
        assertThat(runCatching { reader.decide(old, EnrollmentDecision.Join) }.isFailure).isTrue()
        val fresh = reader.load(invitation = issued).single()
        assertThat(runCatching { reader.decide(fresh, EnrollmentDecision.ChooseRoom(old.roomChoices.last())) }.isFailure).isTrue()
        val row = reader.load(invitation = issued).single()
        val decision = EnrollmentDecision.ChooseRoom(row.roomChoices.last())
        assertThat(reader.decide(row, decision)).isEqualTo(EnrollmentResult.Joined)
        assertThat(runCatching { reader.decide(row, decision) }.isFailure).isTrue()
        assertThat(link.sent.size).isEqualTo(4)
        assertThat(link.sent.last().first).isEqualTo("users.enrollment.join")
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"id":"$id","reviewId":"$request"}"""))
        assertThat(EnrollmentReview(Link(page)).load().single().roomChoices).isEmpty()
        for (invalid in listOf(
            page.replace("!b:", "!a:"), page.replace(request, id), page.replace("!a:", "!bad room:"),
            page.replace(second, second.dropLast(1) + ""","comparison":{}}"""),
            page.replace("roomChoices", """room":$first,"roomChoices"""),
            page.replace("roomChoices", """requestId":"$request","operatorId":"$key","peerDeviceId":"NEW","roomChoices"""),
            page.replace(",$second", ""), page.replace(second, List(6) { second }.joinToString(",")),
        )) {
            assertThat(runCatching { EnrollmentReview(Link(invalid)).load() }.isFailure).isTrue()
        }
    }

    @Test
    fun compareOnlyTheReviewedDeviceWithoutRevokingEitherAccess() = runTest {
        val page = """{"entries":[$login]}"""
        val peer = """{"channelId":"matrix","senderId":"@alex:example.org","peerDeviceId":"DEVICE-B"}"""
        val link = Link(page, """{"reviewId":"$id","peer":$peer}""", """{"reviewId":"$id"}""", """{"reviewId":"$id","revoked":true}""")
            .apply { methods = setOf(PERSONAL_DEVICES) }
        val reader = PersonalDevices(link)
        val row = reader.load().single()
        val match = checkNotNull(reader.identify(row))
        assertThat(match.user).isEqualTo("@alex:example.org")
        assertThat(match.device).isEqualTo("DEVICE-B")
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"identify","reviewId":"$id"}"""))
        assertThat(reader.identify(row)).isNull()
        reader.decide(DeviceDecision(row, DeviceAction.Revoke))
        assertThat(link.sent.last().second).isEqualTo(Json.parseToJsonElement("""{"operation":"revoke","reviewId":"$id"}"""))
        assertThat(runCatching { reader.identify(row) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(4)
    }

    @Test
    fun rejectWrongDeviceReceiptAndStaleOrUnactivatedRows() = runTest {
        val page = """{"entries":[$login]}"""
        val peer = """{"channelId":"matrix","senderId":"@alex:example.org","peerDeviceId":"DEVICE-B"}"""
        val valid = """{"reviewId":"$id","peer":$peer}"""
        for (invalid in listOf(
            valid.replace(id, "wrong"),
            valid.replace("@alex:", "alex:"),
            valid.replace("DEVICE-B", "A B"),
            valid.replace("peerDeviceId", "key"),
            valid.replace("channelId", """extra":true,"channelId"""),
            valid.replace("reviewId", """other":true,"reviewId"""),
        )) {
            val link = Link(page, invalid).apply { methods = setOf(PERSONAL_DEVICES) }
            val reader = PersonalDevices(link)
            val row = reader.load().single()
            assertThat(runCatching { reader.identify(row) }.isFailure).isTrue()
            assertThat(link.sent).hasSize(2)
        }
        val link = Link(page, page.replace("activated", "approved")).apply { methods = setOf(PERSONAL_DEVICES) }
        val reader = PersonalDevices(link)
        val previous = reader.load().single()
        val pending = reader.load().single()
        assertThat(runCatching { reader.identify(previous) }.isFailure).isTrue()
        assertThat(runCatching { reader.identify(pending) }.isFailure).isTrue()
        assertThat(link.sent).hasSize(2)
    }
}

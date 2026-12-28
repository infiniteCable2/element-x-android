// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.launch
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "de-w360dp-h640dp")
class EnrolTest : RobolectricTest() {
    private val creator = "@reader:example.org"
    private val reviewer = "@second:example.org"
    private val grant = "b".repeat(32)
    private val ref = "a".repeat(32)
    private val proof = "c".repeat(32)
    private val code = "sample-value-for-tests"
    private fun row(state: String) =
        """{"ref":"$ref","user":"@ava:example.org","state":"$state","action":"create_local","remaining_ms":60000}"""

    private fun body(user: String, rows: String, role: String) = """
        {"user":"$user","device":"A","requested_by":"$creator","from_device":"A",
        "role":"$role","grant":"$grant","remaining_ms":120000,"entries":[$rows]}
    """.trimIndent()

    private fun box(rows: String, user: String = creator, now: Long = 0L) =
        decodeEnrolInbox(body(user, rows, if (user == creator) "create" else "review"), user, "A", now)

    private fun denied(action: () -> Unit) {
        assertThat(runCatching(action).isFailure).isTrue()
    }

    @Test
    fun personalApprovalDoesNotFallBackToReviewOrAnUnsignedRequest() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val pending = EnrolRow(ref, "@ava:example.org", EnrolState.Pending, now + 60000)
        val inbox = EnrolInbox(
            creator, "PHONE", false, creator, "PHONE", grant, now + 120000, listOf(pending),
            approval = MatrixApproval.Device,
        )
        val access = EnrolAccess(grant, inbox.expires)
        var attempted = false
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = kotlinx.coroutines.flow.flowOf(Unit)
            override suspend fun read(account: SessionId, offset: Int?) = error("Unexpected read")
            override val enrolments = object : Enrolments {
                override suspend fun inbox(account: SessionId) = inbox
                override suspend fun send(account: SessionId, command: EnrolCommand): EnrolReply? {
                    attempted = true
                    return null
                }
            }
        }
        setContent {
            ElementTheme {
                EnrolScreen(SessionId(creator), source, access, false) {}
            }
        }
        onNodeWithText("Wartet auf Prüfung").assertDoesNotExist()
        onNodeWithText("Bestätigung anfordern").assertDoesNotExist()
        onNodeWithText("Bereit zur Bestätigung auf diesem Gerät").assertExists()
        onNodeWithText("Anlegen und Code anzeigen").performClick()
        onNodeWithText("Prüfe den Geräteschlüssel und die Android-Displaysperre.").assertExists()
        runOnIdle { assertThat(attempted).isFalse() }
    }

    @Test
    fun confirmationAcrossRefreshIntervalsSendsOnceAndNeverQueuesAnotherAction() = kotlinx.coroutines.test.runTest {
        val account = SessionId(creator)
        val now = android.os.SystemClock.elapsedRealtime()
        val entry = EnrolRow(ref, "@ava:example.org", EnrolState.Pending, now + 90000, purpose = EnrolPurpose.Unlock)
        val box = EnrolInbox(
            creator, "PHONE", false, creator, "PHONE", grant, now + 120000, listOf(entry),
            lockActions = mapOf(entry.user to EnrolPurpose.Unlock), approval = MatrixApproval.Device,
        )
        val commands = kotlinx.coroutines.channels.Channel<EnrolCommand?>()
        var reads = 0
        var sent = 0
        val api = object : Enrolments {
            override suspend fun inbox(account: SessionId): EnrolInbox? = if (++reads == 1) box else null
            override suspend fun send(account: SessionId, command: EnrolCommand): EnrolReply? {
                sent++
                assertThat(command.body(now)).contains("synthetic-proof")
                return null
            }
        }
        val select = EnrolCommand(box, EnrolAction.Apply, entry)
        val confirm: MatrixConfirmation = { operation, _ ->
            assertThat(operation.operation).isEqualTo("unlock")
            kotlinx.coroutines.delay(31000)
            assertThat(reads).isEqualTo(1)
            assertThat(commands.trySend(select).isSuccess).isFalse()
            "synthetic-proof"
        }
        observeEnrolment(account, api, EnrolAccess(grant, box.expires), false, commands, {}, confirm) {
            if (it is EnrolView.Ready) launch { commands.send(select) }
        }
        assertThat(sent).isEqualTo(1)
    }
    @Test
    fun existingAccessIsNeverImplicitAndCannotUseCreationProofs() {
        val target = "@ava:example.org"
        val list = body(creator, "", "create").dropLast(1) + ""","recovery_users":["$target"]}"""
        val inbox = decodeEnrolInbox(list, creator, "A", 0)
        val request = EnrolCommand(inbox, EnrolAction.Recover, name = target)
        assertThat(request.body(0)).contains("\"recover\"")
        denied { EnrolCommand(box(""), EnrolAction.Recover, name = target).body(1) }
        denied { EnrolCommand(inbox, EnrolAction.Recover, name = "@eve:example.org").body(1) }
        denied { decodeEnrolInbox(list.replace(target, creator), creator, "A", 0) }
        denied { decodeEnrolInbox(list.replace(target, "@ava:foreign.org"), creator, "A", 0) }
        denied { decodeEnrolInbox(list.replace(target, "$target\",\"$target"), creator, "A", 0) }
        denied { decodeEnrolReply(row("pending"), creator, "A", 0, request) }
        val pending = row("pending").replace("create_local", "recover_local")
        assertThat(decodeEnrolReply(pending, creator, "A", 0, request).row.recovery).isTrue()
        val reviewInbox = box(pending, reviewer)
        val item = reviewInbox.rows.single()
        val wrongProof = EnrolReply(box(row("pending")).rows.single(), proof = proof)
        denied { EnrolCommand(reviewInbox, EnrolAction.Approve, item, review = wrongProof).body(1) }
        val confirm = EnrolCommand(reviewInbox, EnrolAction.Approve, item, review = EnrolReply(item, proof = proof))
        assertThat(confirm.body(1)).contains("authorize_recovery")
        val approved = box(pending.replace("pending", "approved"))
        denied { EnrolCommand(approved, EnrolAction.Issue, approved.rows.single()).body(1) }
    }

    @Test
    fun reviewerSeesExplicitExistingAccountAndConsequence() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val box = box(row("pending").replace("create_local", "recover_local"), reviewer, now)
        val reply = EnrolReply(box.rows.single(), proof = proof, lifetime = 60000)
        var sent: String? = null
        setContent { ElementTheme { EnrolContent(EnrolView.Ready(box, reply), {}) {
            sent = it?.body(now)
            true
        } } }
        onNodeWithText("Neue Anmeldung für dieses Konto erlauben?").assertExists()
        onNodeWithText("Angemeldete Geräte bleiben verbunden", substring = true).assertExists()
        onNodeWithText("Anlage genehmigen").assertDoesNotExist()
        onNodeWithText("Anmeldung erlauben").performClick()
        runOnIdle { assertThat(sent).contains("authorize_recovery") }
    }

    @Test
    fun rejectsOtherDevicesSelfApprovalDuplicateEntriesAndUnknownFields() {
        val pending = row("pending")
        val own = body(creator, pending, "create")
        denied { decodeEnrolInbox(own, creator, "B", 0) }
        denied { decodeEnrolInbox(own, reviewer, "A", 0) }
        denied { decodeEnrolInbox(own.replace("create\"", "review\""), creator, "A", 0) }
        denied { box("$pending,$pending") }
        denied { box(pending.replace("ava:example", "ava:foreign")) }
        denied { box(pending.dropLast(1) + ""","login_token":"$code"}""") }
        val inbox = box(pending)
        denied { EnrolCommand(inbox, EnrolAction.Review, inbox.rows.single()).body(0) }
        denied { EnrolCommand(inbox, EnrolAction.Prepare, name = "@another:example.org").body(0) }
        denied { EnrolCommand(inbox, EnrolAction.Prepare, name = "ava").body(inbox.expires) }
        denied { EnrolCommand(inbox, EnrolAction.Prepare, name = "ava").body(0) }
        assertThat(EnrolCommand(inbox, EnrolAction.Prepare, name = "new").body(0)).contains(grant)
    }

    @Test
    fun reviewBoundToRequesterTargetStateAndDevice() {
        val pending = row("pending")
        val inbox = box(pending, reviewer)
        val item = inbox.rows.single()
        val cmd = EnrolCommand(inbox, EnrolAction.Review, item)
        val json = pending.dropLast(1) + ""","requested_by":"$creator","device":"A","confirmation":"$proof","login_ms":30000}"""
        val response = decodeEnrolReply(json, reviewer, "A", 0, cmd)
        assertThat(response.toString()).doesNotContain(proof)
        assertThat(EnrolCommand(inbox, EnrolAction.Approve, item, review = response).body(1)).contains(proof)
        denied { decodeEnrolReply(json.replace("ava", "eve"), reviewer, "A", 0, cmd) }
        denied { decodeEnrolReply(json.replace("reader", "other"), reviewer, "A", 0, cmd) }
        denied { decodeEnrolReply(json.replace(ref, grant), reviewer, "A", 0, cmd) }
        val approved = box(row("approved"), reviewer)
        denied { EnrolCommand(approved, EnrolAction.Issue, approved.rows.single()).body(0) }
        assertThat(response.current(approved, 3)).isFalse()
    }

    @Test
    fun ambiguousDeviceUseDoesNotConfirmLoginOrRestoreAnIssuedCode() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val entry = row("admitted").dropLast(1) + ""","login":"ambiguous"}"""
        val inbox = box(entry, reviewer, now)
        val issued = box(entry.replace("admitted", "issued"), creator, now)
        assertThat(EnrolReply(issued.rows.single(), code = code).current(issued, now)).isFalse()
        denied { box(entry.replace("ambiguous", "unrecognized")) }
        denied { box(entry.replace("admitted", "pending")) }
        denied { box(entry.dropLast(1) + ""","device_id":"OTHER"}""") }
        val visible = androidx.compose.runtime.mutableStateOf(inbox)
        setContent { ElementTheme { EnrolContent(EnrolView.Ready(visible.value, null), {}) { error("No action") } } }
        onNodeWithText("Mehrere Sitzungen unter derselben Geräte-ID", substring = true).assertExists()
        onNodeWithText("Matrix-Gerät genutzt", substring = true).assertDoesNotExist()
        runOnIdle { visible.value = box(entry.replace("ambiguous", "device_seen"), reviewer, now) }
        onNodeWithText("Matrix-Gerät genutzt. OpenClaw-Zugang separat prüfen.").assertExists()
        runOnIdle { visible.value = box(entry.replace("ambiguous", "consumed"), reviewer, now) }
        onNodeWithText("Matrix-Gerät genutzt", substring = true).assertDoesNotExist()
        onNodeWithText("Code verbraucht. Gerät nicht bestätigt.").assertExists()
    }

    @Test
    fun lockCommandsCannotBeConvertedToLoginsOrOtherLockChanges() {
        val user = "@ava:example.org"
        val rows = row("approved").replace("create_local", "lock_local")
        val list = body(creator, rows, "create").dropLast(1) + ""","lock_actions":{"$user":"lock"}}"""
        val inbox = decodeEnrolInbox(list, creator, "A", 0)
        val item = inbox.rows.single()
        val apply = EnrolCommand(inbox, EnrolAction.Apply, item)
        assertThat(apply.body(1)).contains("apply_lock")
        assertThat(decodeEnrolReply(rows.replace("approved", "applied"), creator, "A", 1, apply).row.state).isEqualTo(EnrolState.Applied)
        denied { EnrolCommand(inbox, EnrolAction.Issue, item).body(1) }
        denied { EnrolCommand(inbox, EnrolAction.Unlock, name = user).body(1) }
        denied { EnrolCommand(inbox, EnrolAction.Recover, name = user).body(1) }
        denied { EnrolCommand(box(rows), EnrolAction.Apply, item).body(1) }
        denied { decodeEnrolInbox(list.replace(user, creator), creator, "A", 0) }
        denied { decodeEnrolInbox(list.replace(user, "@ava:remote.org"), creator, "A", 0) }
        denied { decodeEnrolInbox(list.replace("\"lock\"", "\"disable\""), creator, "A", 0) }
        denied { box(row("applied")) }
        denied { box(rows.replace("approved", "created")) }
        denied { decodeEnrolReply(rows.replace("approved", "applied").replace("lock_local", "unlock_local"), creator, "A", 1, apply) }
        val reviewBox = box(rows.replace("approved", "pending"), reviewer)
        val approval = EnrolReply(reviewBox.rows.single(), proof = proof)
        assertThat(approval.current(reviewBox, 1)).isTrue()
        assertThat(approval.current(box(rows.replace("approved", "pending").replace("lock_local", "unlock_local"), reviewer), 1)).isFalse()
    }

    @Test
    fun lockActionIsDisabledWhenNoLongerOfferedByMatrix() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val rows = row("approved").replace("create_local", "lock_local")
        val json = body(creator, rows, "create").dropLast(1) + ""","lock_actions":{"@ava:example.org":"lock"}}"""
        val approved = decodeEnrolInbox(json, creator, "A", now)
        val changed = decodeEnrolInbox(json.replace("\"lock\"", "\"unlock\""), creator, "A", now)
        val state = androidx.compose.runtime.mutableStateOf(changed)
        var sent: String? = null
        setContent {
            ElementTheme {
                EnrolContent(EnrolView.Ready(state.value, null), {}) {
                    sent = it?.body(now)
                    true
                }
            }
        }
        denied { EnrolCommand(changed, EnrolAction.Apply, changed.rows.single()).body(now) }
        val execute = hasText("Matrix-Konto sperren") and hasClickAction()
        onNode(execute).assertIsNotEnabled()
        runOnIdle { state.value = approved }
        onNode(execute).assertIsEnabled().performClick()
        assertThat(sent).contains("apply_lock")
        assertThat(sent).contains("@ava:example.org")
    }

    @Test
    fun unlockingWarnsAboutOldSessionsAndRequiresSpecificApproval() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val inbox = box(row("pending").replace("create_local", "unlock_local"), reviewer, now)
        val approval = EnrolReply(inbox.rows.single(), proof = proof)
        var sent: String? = null
        setContent {
            ElementTheme {
                EnrolContent(EnrolView.Ready(inbox, approval), {}) {
                    sent = it?.body(now)
                    true
                }
            }
        }
        onNodeWithText("auch auf verlorenen Geräten", substring = true).assertExists()
        onNodeWithText("Sperrung freigeben").assertDoesNotExist()
        onNodeWithText("Entsperrung freigeben").performClick()
        assertThat(sent).contains("authorize_unlock")
    }

    @Test
    fun logoutRequiresLockedTargetAndExactDevice() {
        val user = "@ava:example.org"
        val rows = row("approved").replace("create_local", "logout_local").dropLast(1) + ""","target_device":"PHONE"}"""
        val list = body(creator, rows, "create").dropLast(1) +
            ""","lock_actions":{"$user":"unlock"},"logout_devices":{"$user":{"PHONE":"$proof"}}}"""
        val box = decodeEnrolInbox(list, creator, "A", 0)
        val item = box.rows.single()
        val request = EnrolCommand(box, EnrolAction.Logout, name = user, targetDevice = "PHONE")
        assertThat(request.body(1)).contains(""""ticket":"$proof"""")
        denied { EnrolCommand(box, EnrolAction.Logout, name = user, targetDevice = "OTHER").body(1) }
        denied { EnrolCommand(box, EnrolAction.Issue, item).body(1) }
        denied { EnrolCommand(box, EnrolAction.Apply, item, targetDevice = "OTHER").body(1) }
        val apply = EnrolCommand(box, EnrolAction.Apply, item)
        assertThat(apply.body(1)).contains("apply_logout")
        assertThat(apply.body(1)).doesNotContain("ticket")
        val response = rows.replace("approved", "applied")
        assertThat(decodeEnrolReply(response, creator, "A", 1, apply).row.targetDevice).isEqualTo("PHONE")
        denied { decodeEnrolReply(response.replace("PHONE", "OTHER"), creator, "A", 1, apply) }
        denied { decodeEnrolInbox(list.replace("unlock", "lock"), creator, "A", 0) }
        denied { decodeEnrolInbox(list.replace("PHONE", "a b"), creator, "A", 0) }
        denied { decodeEnrolInbox(list.replace("logout_local", "lock_local"), creator, "A", 0) }
        denied { decodeEnrolInbox(list.replace(proof, "bad"), creator, "A", 0) }
    }

    @Test
    fun logoutReviewBindsConfirmationAndDisplaysDevice() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val pending = row("pending").replace("create_local", "logout_local").dropLast(1) + ""","target_device":"PHONE"}"""
        val inbox = box(pending, reviewer, now)
        val review = EnrolReply(inbox.rows.single(), proof = proof)
        val changed = box(pending.replace("PHONE", "OTHER"), reviewer, now)
        assertThat(review.current(changed, now)).isFalse()
        denied { EnrolCommand(changed, EnrolAction.Approve, changed.rows.single(), review = review).body(now) }
        var sent: String? = null
        setContent {
            ElementTheme {
                EnrolContent(EnrolView.Ready(inbox, review), {}) {
                    sent = it?.body(now)
                    true
                }
            }
        }
        onNodeWithText("alle Matrix-Sitzungen dieser Geräte-ID", substring = true).assertExists()
        onNodeWithText("Entsperrung freigeben").assertDoesNotExist()
        onNodeWithText("Abmeldung freigeben").performClick()
        assertThat(sent).contains("authorize_logout")
        assertThat(sent).contains("PHONE")
    }

    @Test
    fun codeIsTransientAndMustStillBeWaiting() {
        val approved = box(row("approved"))
        val cmd = EnrolCommand(approved, EnrolAction.Issue, approved.rows.single())
        val issued = row("issued").dropLast(1)
        val json = issued + ""","login_token":"$code","login_ms":2000}"""
        val reply = decodeEnrolReply(json, creator, "A", 0, cmd)
        val waiting = box(issued + ""","login":"waiting"}""")
        assertThat(reply.current(waiting, 1999)).isTrue()
        assertThat(reply.current(waiting, 2000)).isFalse()
        assertThat(reply.current(box(issued + ""","login":"consumed"}"""), 1)).isFalse()
        assertThat(reply.current(box(row("cancelled")), 1)).isFalse()
        assertThat(reply.toString()).doesNotContain(code)
        denied { decodeEnrolReply(json, creator, "B", 0, cmd) }
        denied { decodeEnrolReply(json.replace(code, "tiny"), creator, "A", 0, cmd) }
    }

    @Test
    fun busyRefreshKeepsDraftAndRequiresAnotherTap() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val inbox = box("", now = now)
        var accepting = false
        var accepted = 0
        setContent {
            ElementTheme {
                EnrolContent(EnrolView.Ready(inbox, null), {}) {
                    if (accepting && it != null) accepted++
                    accepting
                }
            }
        }
        onNodeWithText("Benutzername für neues Konto").performTextInput("ava")
        val prepare = "Bestätigung anfordern"
        onNodeWithText(prepare).performClick()
        onNodeWithText("Nicht gesendet", substring = true).assertExists()
        onNodeWithText("ava").assertExists()
        runOnIdle { accepting = true }
        runOnIdle { assertThat(accepted).isEqualTo(0) }
        onNodeWithText(prepare).performClick()
        onNodeWithText("Nicht gesendet", substring = true).assertDoesNotExist()
        onNodeWithText("ava").assertDoesNotExist()
        runOnIdle { assertThat(accepted).isEqualTo(1) }
    }

    @Test
    fun approvalCannotDisappearIntoABusyRefresh() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val inbox = box(row("pending").replace("create_local", "recover_local"), reviewer, now)
        val reply = EnrolReply(inbox.rows.single(), proof = proof, lifetime = 60000)
        val commands = kotlinx.coroutines.channels.Channel<EnrolCommand?>()
        var received: EnrolCommand? = null
        setContent {
            ElementTheme {
                EnrolContent(EnrolView.Ready(inbox, reply), {}) { commands.trySend(it).isSuccess }
            }
        }
        val confirm = "Anmeldung erlauben"
        onNodeWithText(confirm).performClick()
        onNodeWithText(confirm).assertExists()
        onNodeWithText("Nicht gesendet", substring = true).assertExists()
        val reader = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val job = reader.launch { received = commands.receive() }
        try {
            runOnIdle { assertThat(received).isNull() }
            onNodeWithText(confirm).performClick()
            onNodeWithText(confirm).assertDoesNotExist()
            runOnIdle { assertThat(received?.body(now)).contains("authorize_recovery") }
        } finally {
            job.cancel()
        }
    }

    @Test
    fun cancellingDialogHidesCodeEvenWhileRefreshIsBusy() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val waiting = box(row("issued").dropLast(1) + ""","login":"waiting"}""", now = now)
        val result = EnrolReply(waiting.rows.single(), code = code)
        setContent { ElementTheme { EnrolContent(EnrolView.Ready(waiting, result), {}) {
            check(it == null)
            false
        } } }
        onNodeWithText(code).assertExists()
        onNodeWithText("Anlage genehmigen").assertDoesNotExist()
        onNodeWithText("Code ausblenden").performClick()
        onNodeWithText(code).assertDoesNotExist()
        onNodeWithText("Code zurückziehen").assertExists()
    }

    @Test
    fun lostCreateReplyRefreshesWithoutResendingOrRevealingCode() = kotlinx.coroutines.test.runTest {
        val account = io.element.android.libraries.matrix.api.core.SessionId(creator)
        val commands = kotlinx.coroutines.channels.Channel<EnrolCommand?>(2)
        var sends = 0
        var reads = 0
        var closed = false
        val source = object : Enrolments {
            override suspend fun inbox(account: io.element.android.libraries.matrix.api.core.SessionId): EnrolInbox? {
                val now = android.os.SystemClock.elapsedRealtime()
                return when (++reads) {
                    1 -> box(row("approved"), now = now)
                    2 -> box(row("issued").dropLast(1) + ""","login":"waiting"}""", now = now)
                    else -> null
                }
            }
            override suspend fun send(account: io.element.android.libraries.matrix.api.core.SessionId, command: EnrolCommand): EnrolReply {
                check(command.action == EnrolAction.Issue)
                sends++
                throw java.io.IOException()
            }
        }
        var uncertain = false
        val access = EnrolAccess(grant, android.os.SystemClock.elapsedRealtime() + 100000)
        observeEnrolment(account, source, access, false, commands, { closed = true }) { view ->
            when (view) {
                EnrolView.Checking -> Unit
                EnrolView.Unavailable -> error("Lost write treated as a failed read")
                EnrolView.Unknown -> {
                    uncertain = true
                    commands.trySend(null)
                }
                is EnrolView.Ready -> {
                    check(view.response == null)
                    val item = view.box.rows.single()
                    commands.trySend(if (item.state == EnrolState.Approved) EnrolCommand(view.box, EnrolAction.Issue, item) else null)
                }
            }
        }
        assertThat(uncertain && closed).isTrue()
        assertThat(sends).isEqualTo(1)
        assertThat(reads).isEqualTo(3)
    }

    @Test
    fun temporaryReadLossRecoversButOfflineScreenExpiresEvenWithoutInput() = kotlinx.coroutines.test.runTest {
        for (recover in listOf(true, false)) {
            val commands = kotlinx.coroutines.channels.Channel<EnrolCommand?>()
            val access = EnrolAccess(grant, android.os.SystemClock.elapsedRealtime() + 30000)
            var reads = 0
            var closes = 0
            val views = mutableListOf<EnrolView>()
            val source = object : Enrolments {
                override suspend fun inbox(account: SessionId): EnrolInbox? {
                    reads++
                    if (reads == 1 || !recover) throw java.io.IOException()
                    if (reads == 2) return box("", now = android.os.SystemClock.elapsedRealtime())
                    return null
                }
                override suspend fun send(account: SessionId, command: EnrolCommand): EnrolReply = error("No writes")
            }
            observeEnrolment(SessionId(creator), source, access, false, commands, { closes++ }) { views.add(it) }
            assertThat(views.first()).isEqualTo(EnrolView.Unavailable)
            assertThat(views).doesNotContain(EnrolView.Unknown)
            assertThat(views.any { it is EnrolView.Ready }).isEqualTo(recover)
            assertThat(views.last()).isEqualTo(EnrolView.Checking)
            assertThat(reads).isEqualTo(3)
            assertThat(closes).isEqualTo(1)
        }
    }

    @Test
    fun accessRequestsRecoverAfterReadFailureAndStopOnRevocation() = kotlinx.coroutines.test.runTest {
        val commands = kotlinx.coroutines.channels.Channel<GrantCommand?>()
        var reads = 0
        var closed = false
        val source = object : MatrixGrants {
            override suspend fun reviewer(account: SessionId) = true
            override suspend fun inbox(account: SessionId) = when (++reads) {
                1 -> throw java.io.IOException()
                2 -> GrantInbox(true, emptyList())
                else -> null
            }
            override suspend fun send(account: SessionId, command: GrantCommand): GrantEntry = error("No writes")
        }
        val views = mutableListOf<GrantView>()
        observeGrants(SessionId(reviewer), source, commands, { closed = true }) { views.add(it) }
        assertThat(views).contains(GrantView.Unavailable)
        assertThat(views).doesNotContain(GrantView.Unknown)
        assertThat(views.filterIsInstance<GrantView.Ready>()).hasSize(1)
        assertThat(reads).isEqualTo(3)
        assertThat(closed).isTrue()
    }

    @Test
    fun uncertainWriteClosesAtDeadlineWithoutRetry() = kotlinx.coroutines.test.runTest {
        val commands = kotlinx.coroutines.channels.Channel<EnrolCommand?>(1)
        var sends = 0
        val source = object : Enrolments {
            override suspend fun inbox(account: SessionId) = box(row("approved"), now = android.os.SystemClock.elapsedRealtime())
            override suspend fun send(account: SessionId, command: EnrolCommand): EnrolReply {
                sends++
                throw java.io.IOException()
            }
        }
        val access = EnrolAccess(grant, android.os.SystemClock.elapsedRealtime() + 5000)
        var closed = false
        var unknown = false
        observeEnrolment(SessionId(creator), source, access, false, commands, { closed = true }) { view ->
            if (view == EnrolView.Unknown) unknown = true
            if (view is EnrolView.Ready) commands.trySend(EnrolCommand(view.box, EnrolAction.Issue, view.box.rows.single()))
        }
        assertThat(unknown && closed).isTrue()
        assertThat(sends).isEqualTo(1)
    }

    @Test
    fun incompleteSessionsRequireScopedDisjointAccounts() {
        val fields = ""","lock_actions":{},"incomplete_sessions":["@ava:example.org"]}"""
        val valid = body(creator, "", "create").dropLast(1) + fields
        val checked = decodeEnrolInbox(valid, creator, "A", 0)
        assertThat(checked.incompleteSessions).containsExactly("@ava:example.org")
        denied { EnrolCommand(checked, EnrolAction.Unlock, name = "@ava:example.org").body(1) }
        denied { EnrolCommand(checked, EnrolAction.Recover, name = "@ava:example.org").body(1) }
        for (invalid in listOf(
            valid.replace("example.org\"]", "elsewhere.org\"]"),
            valid.replace("@ava:", "@reader:"),
            valid.replace("\"@ava:example.org\"", "\"@ava:example.org\",\"@ava:example.org\""),
            valid.replace("\"@ava:example.org\"", "42"),
            valid.replace("\"@ava:example.org\"", ""),
            valid.replace("\"lock_actions\":{},", ""),
            valid.replace("{}", """{"@ava:example.org":"unlock"}"""),
            valid.dropLast(1) + ""","recovery_users":["@ava:example.org"]}""",
            valid.replace("{}", (1..24).joinToString(",", "{", "}") { """"@u$it:example.org":"lock"""" }),
        )) {
            denied { decodeEnrolInbox(invalid, creator, "A", 0) }
        }
        denied { decodeEnrolInbox(body(reviewer, "", "review").dropLast(1) + fields, reviewer, "A", 0) }
    }

    @Test
    fun lockedAccountWarningAppearsAndClearsOnlyOnFreshStatus() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val approved = row("approved").replace("create_local", "unlock_local")
        val prefix = body(creator, approved, "create").dropLast(1)
        val healthy = decodeEnrolInbox(prefix + ""","lock_actions":{"@ava:example.org":"unlock"}}""", creator, "A", now)
        val blocked = decodeEnrolInbox(prefix + ""","lock_actions":{},"incomplete_sessions":["@ava:example.org"]}""", creator, "A", now)
        val state = androidx.compose.runtime.mutableStateOf(healthy)
        setContent {
            ElementTheme {
                EnrolContent(EnrolView.Ready(state.value, null), {}) { error("Unexpected action") }
            }
        }
        val warning = "Konto bleibt gesperrt"
        val execute = hasText("Matrix-Konto entsperren") and hasClickAction()
        onNodeWithText(warning).assertDoesNotExist()
        onNode(execute).assertIsEnabled()
        runOnIdle { state.value = blocked }
        onNodeWithText(warning).assertIsDisplayed()
        onNodeWithText("fehlt der Geräteeintrag", substring = true).assertIsDisplayed()
        denied { EnrolCommand(blocked, EnrolAction.Apply, blocked.rows.single()).body(now) }
        onNodeWithText("Entsperrung beantragen").assertDoesNotExist()
        runOnIdle { state.value = healthy }
        onNodeWithText(warning).assertDoesNotExist()
        onNode(execute).assertIsEnabled()
    }

    private val peer = VerifiedMatrixDevice("@ava:example.org", "LOST")

    private fun locked(
        now: Long = 0L,
        ticket: String = proof,
        session: String = "A",
        login: String = creator,
        access: String = grant,
        rows: List<EnrolRow> = emptyList(),
    ) = EnrolInbox(
        login, session, false, login, session, access, now + 120000, rows,
        lockActions = mapOf(peer.user to EnrolPurpose.Unlock),
        logoutDevices = mapOf(peer.user to mapOf("LOST" to ticket, "OTHER" to ref)),
    )

    @Test
    fun logoutProposalChecksGrantDeviceTicketAndExpiry() {
        val proposal = checkNotNull(LogoutProposal.from(locked(), peer, 0))
        val current = checkNotNull(proposal.request(locked(), 1))
        assertThat(current.user).isEqualTo(peer.user)
        assertThat(current.action).isEqualTo(EnrolAction.Logout)
        assertThat(current.targetDevice).isEqualTo(peer.device)
        assertThat(current.body(1)).contains(proof)
        assertThat(proposal.toString()).doesNotContain(proof)
        assertThat(proposal.toString()).doesNotContain(peer.user)
        assertThat(proposal.request(locked(ticket = "e".repeat(32)), 1)).isNull()
        assertThat(proposal.request(locked(session = "B"), 1)).isNull()
        assertThat(proposal.request(locked(login = reviewer), 1)).isNull()
        assertThat(proposal.request(locked(access = ref), 1)).isNull()
        assertThat(proposal.request(locked(), GATEWAY_SNAPSHOT_MS)).isNull()
        assertThat(proposal.request(locked(now = -119999), 1)).isNull()
        assertThat(proposal.request(box(""), 1)).isNull()
        assertThat(proposal.request(box("", reviewer), 1)).isNull()
        assertThat(LogoutProposal.from(locked(), VerifiedMatrixDevice(peer.user, "NEW"), 1)).isNull()
        assertThat(LogoutProposal.from(locked(), VerifiedMatrixDevice("@other:example.org", "LOST"), 1)).isNull()
        assertThat(LogoutProposal.from(locked(), peer, 120000)).isNull()
        val conflict = EnrolRow(ref, peer.user, EnrolState.Pending, 30000, purpose = EnrolPurpose.Unlock)
        assertThat(proposal.request(locked(rows = listOf(conflict)), 1)).isNull()
    }

    @Test
    fun logoutProposalNeedsExplicitChoiceAndDoesNotOfferOtherDevices() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val box = locked(now)
        val proposal = checkNotNull(LogoutProposal.from(box, peer, now))
        val visible = androidx.compose.runtime.mutableStateOf(box)
        val sends = mutableListOf<EnrolCommand>()
        setContent {
            ElementTheme {
                EnrolContent(EnrolView.Ready(visible.value, null), {}, proposal) { command ->
                    sends += checkNotNull(command)
                    false
                }
            }
        }
        val action = "Abmeldung für LOST beantragen"
        onNodeWithText("Abmeldung für OTHER beantragen").assertDoesNotExist()
        onNodeWithText("Entsperrung beantragen").assertDoesNotExist()
        onNodeWithText("Benutzername für neues Konto").assertDoesNotExist()
        onNodeWithText(peer.user).assertIsDisplayed()
        onNodeWithText("Geräte-ID LOST").assertIsDisplayed()
        runOnIdle { assertThat(sends).isEmpty() }
        onNodeWithText(action).performClick()
        runOnIdle {
            assertThat(sends.single().targetDevice).isEqualTo(peer.device)
            assertThat(sends.single().box).isSameInstanceAs(box)
            visible.value = locked(now, ticket = "d".repeat(32))
        }
        onNodeWithText(action).assertDoesNotExist()
        onNodeWithText("Geräte-ID LOST").assertDoesNotExist()
        onNodeWithText("nicht mehr bestätigt", substring = true).assertIsDisplayed()
        runOnIdle { assertThat(sends).hasSize(1) }
    }

    @Test
    fun knownNamesNeverStartAnotherRegistration() {
        val target = "@ava:example.org"
        val active = body(creator, "", "create").dropLast(1)
        val existing = listOf(
            box(row("pending")),
            box(row("approved")),
            box(row("creating")),
            box(row("created")),
            box(row("issued").dropLast(1) + ""","login":"expired"}"""),
            box(row("admitted").dropLast(1) + ""","login":"device_seen"}"""),
            decodeEnrolInbox(active + ""","recovery_users":["$target"]}""", creator, "A", 0),
            decodeEnrolInbox(active + ""","lock_actions":{"$target":"unlock"}}""", creator, "A", 0),
            decodeEnrolInbox(active + ""","lock_actions":{},"incomplete_sessions":["$target"]}""", creator, "A", 0),
        )
        for (inbox in existing) {
            denied { EnrolCommand(inbox, EnrolAction.Prepare, name = "ava").body(0) }
            assertThat(EnrolCommand(inbox, EnrolAction.Prepare, name = "ava2").body(0)).contains("\"local\":\"ava2\"")
        }
        denied { EnrolCommand(box(""), EnrolAction.Prepare, name = "reader").body(0) }
        denied {
            decodeEnrolInbox(active + ""","recovery_users":["$target"],"lock_actions":{"$target":"unlock"}}""", creator, "A", 0)
        }
        assertThat(box(row("cancelled")).creationBlock(target)).isNull()
        assertThat(box(row("conflict")).creationBlock(target)).isNull()
        assertThat(box(row("uncertain")).creationBlock(target)).isNull()
    }

    @Test
    fun existingLoginOffersOnlyExplicitRecoveryForThatAccount() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val user = "@ava:example.org"
        val json = body(creator, "", "create").dropLast(1) + ""","recovery_users":["$user"],"lock_actions":{"$user":"lock"}}"""
        val inbox = decodeEnrolInbox(json, creator, "A", now)
        val sent = mutableListOf<String>()
        setContent {
            ElementTheme {
                EnrolContent(EnrolView.Ready(inbox, null), {}) {
                    if (it != null) sent.add(it.body(now))
                    true
                }
            }
        }
        onNodeWithText("Benutzername für neues Konto").performTextInput("ava")
        onNodeWithText("Bestätigung anfordern").assertIsNotEnabled()
        onNodeWithText("Du kannst einen neuen Zugang beantragen", substring = true).assertExists()
        onNodeWithText("Angemeldete Geräte bleiben verbunden", substring = true).assertExists()
        runOnIdle { assertThat(sent).isEmpty() }
        onNodeWithText("Zugang für $user anfragen").performClick()
        runOnIdle {
            assertThat(sent).hasSize(1)
            assertThat(sent.single()).contains("\"action\":\"recover\"")
            assertThat(sent.single()).contains("\"user\":\"$user\"")
            assertThat(sent.single()).contains(grant)
        }
    }

    @Test
    fun registrationConflictDoesNotClaimANameWasTaken() = runAndroidComposeUiTest<ComponentActivity> {
        val box = box(row("conflict"), now = android.os.SystemClock.elapsedRealtime())
        setContent { ElementTheme { EnrolContent(EnrolView.Ready(box, null), {}) { error("No request expected") } } }
        onNodeWithText("Benutzername bereits vergeben").assertDoesNotExist()
        onNodeWithText("Anfrage nicht abgeschlossen", substring = true).assertExists()
    }

    @Test
    fun draftFollowsCurrentRightsAndCannotRestoreAnOldGrant() = runAndroidComposeUiTest<ComponentActivity> {
        val now = android.os.SystemClock.elapsedRealtime()
        val user = "@ava:example.org"
        fun offered(rows: String, grantId: String = grant): EnrolInbox {
            val json = body(creator, rows, "create").replace(grant, grantId).dropLast(1)
            return decodeEnrolInbox(json + ""","recovery_users":["$user"]}""", creator, "A", now)
        }
        val state = androidx.compose.runtime.mutableStateOf(offered(""))
        setContent { ElementTheme { EnrolContent(EnrolView.Ready(state.value, null), {}) { error("No request expected") } } }
        onNodeWithText("Benutzername für neues Konto").performTextInput("ava")
        onNodeWithText("Du kannst einen neuen Zugang beantragen", substring = true).assertExists()
        runOnIdle { state.value = offered(row("pending").replace("create_local", "recover_local")) }
        onNodeWithText("läuft bereits eine Anfrage", substring = true).assertExists()
        onNodeWithText("Bestätigung anfordern").assertIsNotEnabled()
        runOnIdle {
            val inbox = body(creator, "", "create").dropLast(1) + ""","lock_actions":{"$user":"unlock"}}"""
            state.value = decodeEnrolInbox(inbox, creator, "A", now)
        }
        onNodeWithText("Das Matrix-Konto $user besteht bereits.").assertExists()
        onNodeWithText("Zugang für $user anfragen").assertDoesNotExist()
        onNodeWithText("Bestätigung anfordern").assertIsNotEnabled()
        runOnIdle { state.value = offered("", "d".repeat(32)) }
        onNodeWithText("ava").assertDoesNotExist()
        onNodeWithText("Du kannst einen neuen Zugang beantragen", substring = true).assertDoesNotExist()
        onNodeWithText("Bestätigung anfordern").assertIsNotEnabled()
    }
}

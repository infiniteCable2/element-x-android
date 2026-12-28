/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AssistantNavigationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import io.element.android.compound.theme.ElementTheme
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Config(qualifiers = "de-w360dp-h640dp")
class ManagementScreenTest : RobolectricTest() {
    @Test
    fun newResultAppearsOnceAboveActionsAfterLongReviewWithoutPinningTheScroll() = runAndroidComposeUiTest<ComponentActivity> {
        val progress = mutableStateOf<ManagementProgress?>(ManagementProgress.AwaitingReply)
        val message = mutableStateOf<Int?>(R.string.member_access_other)
        val result = "Die aktuelle Zuordnung weicht von beiden Ständen ab. Lade die Personenliste neu."
        setContent {
            ElementTheme {
                val scroll = rememberScrollState()
                Column(Modifier.verticalScroll(scroll)) {
                    Text("Verwaltung")
                    ManagementNotice(message.value, progress.value, scroll)
                    repeat(60) { Text("Eintrag $it") }
                }
            }
        }
        onNodeWithText("Eintrag 59").performScrollTo().assertIsDisplayed()
        onNodeWithText(result).assertDoesNotExist()
        runOnIdle { progress.value = null }
        onAllNodesWithText(result).assertCountEquals(1)
        onNodeWithText(result).assertIsDisplayed()
        onNodeWithText("Eintrag 59").performScrollTo().assertIsDisplayed()
        runOnIdle { message.value = R.string.member_access_previous }
        onNodeWithText("Die bisherige Rolle und der bisherige Agent sind aktuell zugeordnet.").assertIsDisplayed()
        onNodeWithText(result).assertDoesNotExist()
    }

    @Test
    fun emptyInboxCanBeRefreshedAndDoesNotShowAnInvitationUntilReloaded() = runAndroidComposeUiTest<ComponentActivity> {
        val rows = mutableStateOf<List<EnrollmentRow>?>(emptyList())
        val scoped = mutableStateOf(false)
        setContent {
            ElementTheme {
                Column {
                    InboxReviewContent(rows.value, scoped.value, { rows.value = listOf(request) }) { row ->
                        ReviewRow(row, true) { error("Unexpected decision") }
                    }
                }
            }
        }
        onNodeWithText("Keine offenen Einladungen oder Anmeldeanfragen.").assertIsDisplayed()
        onNodeWithText(request.sender).assertDoesNotExist()
        runOnIdle { scoped.value = true }
        onNodeWithText("In deinem Eingang sind für diese Person", substring = true).assertIsDisplayed()
        runOnIdle { rows.value = null }
        onNodeWithText("In deinem Eingang sind für diese Person", substring = true).assertDoesNotExist()
        onNodeWithText("Die Anmeldeanfragen haben sich geändert.", substring = true).assertIsDisplayed()
        onNodeWithText(request.sender).assertDoesNotExist()
        onNodeWithText("Aktualisieren").performClick()
        onNodeWithText(request.sender).assertIsDisplayed()
        onNodeWithText("Die Anmeldeanfragen haben sich geändert.", substring = true).assertDoesNotExist()
    }

    @Test
    fun changedInboxHidesThePreviousPersonAndKeepsOnlyTheReloadAction() = runAndroidComposeUiTest<ComponentActivity> {
        val changed = mutableStateOf(false)
        var refreshed = 0
        setContent {
            ElementTheme {
                Column {
                    InboxReviewContent(if (changed.value) null else listOf(request), false, { refreshed++ }) { row ->
                        ReviewRow(row, true) { error("Unexpected decision") }
                    }
                }
            }
        }
        onNodeWithText(request.sender).assertIsDisplayed()
        runOnIdle { changed.value = true }
        onNodeWithText(request.sender).assertDoesNotExist()
        onNodeWithText("Die Anmeldeanfragen haben sich geändert.", substring = true).assertIsDisplayed()
        onNodeWithText("Aktualisieren").performClick()
        runOnIdle { assertThat(refreshed).isEqualTo(1) }
    }

    @Test
    fun comparisonAppearsAboveProfileDetailsWithoutMakingADecision() = runAndroidComposeUiTest<ComponentActivity> {
        val comparison = EnrollmentRow.Comparison("PHONE", emptyList(), listOf("🐶", "🐱", "🦁", "🐎", "🦄", "🐷", "🐘"))
        val row = request.copy(
            applicant = null,
            assignment = EnrollmentRow.Assignment("Example", "main"),
            room = EnrollmentRow.RoomOffer("review", "!room:example.org", comparison),
        )
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ReviewRow(row, true) { error("Unexpected decision") } }
            }
        }
        val person = onNodeWithText(row.sender).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val symbols = onNodeWithText(comparison.symbols.joinToString("  ")).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertThat(symbols.top).isGreaterThan(person.bottom)
        onNodeWithText("Stimmt überein").performScrollTo().performClick()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        onNodeWithText("Anmeldung erlauben").assertDoesNotExist()
    }

    @Test
    fun followingAnInvitationOffersOnlyAStopControlAndNeverSubmitsADecision() = runAndroidComposeUiTest<ComponentActivity> {
        val row = request.copy(applicant = null, assignment = EnrollmentRow.Assignment("Example", "main"))
        val selected = mutableStateOf<InvitationWatch?>(null)
        setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val watch = selected.value
                if (watch == null) {
                    ReviewRow(row, true, follow = { selected.value = InvitationWatch(row) }) { error("Unexpected decision") }
                } else {
                    InvitationWaiting(watch)
                }
            }
        }
        onNodeWithText("Auf nächsten Schritt warten").performScrollTo().performClick()
        onNodeWithText(row.sender).assertIsDisplayed()
        onNodeWithText("Auf nächsten Schritt warten").assertDoesNotExist()
        onNodeWithText("Warten beenden").performScrollTo().performClick()
        runOnIdle { assertThat(checkNotNull(selected.value).stop.isCompleted).isTrue() }
    }

    @Test
    fun restoredManagementWaitsForAssistanceAndClosesWhenDisabled() = runAndroidComposeUiTest<ComponentActivity> {
        val state = MutableStateFlow<AssistantNavigationState?>(null)
        val navigation = state.filterNotNull()
        var closed = 0
        setContent { ManagementVisibility(navigation, { closed++ }) { Text("Management") } }
        onNodeWithText("Management").assertDoesNotExist()
        runOnIdle {
            assertThat(closed).isEqualTo(0)
            state.value = AssistantNavigationState(visible = true)
        }
        onNodeWithText("Management").assertIsDisplayed()
        runOnIdle { state.value = AssistantNavigationState(visible = false) }
        onNodeWithText("Management").assertDoesNotExist()
        runOnIdle { assertThat(closed).isEqualTo(1) }
    }

    @Test
    fun disabledOrFailedAssistanceNeverOpensRestoredManagement() = runAndroidComposeUiTest<ComponentActivity> {
        val disabled = MutableStateFlow(AssistantNavigationState(visible = false))
        val failed = kotlinx.coroutines.flow.flow<AssistantNavigationState> { error("Unavailable") }
        var closed = 0
        setContent {
            ManagementVisibility(disabled, { closed++ }) { error("Disabled") }
            ManagementVisibility(failed, { closed++ }) { error("Unavailable") }
        }
        runOnIdle { assertThat(closed).isEqualTo(2) }
    }

    @Test
    fun peopleEntryTracksDirectoryAccessWithoutInvitationRights() = runAndroidComposeUiTest<ComponentActivity> {
        val methods = mutableStateOf(setOf(MANAGEMENT_DIRECTORY))
        var opened: ManagementSection? = null
        setContent {
            ElementTheme {
                ManagementHome(androidx.compose.foundation.lazy.rememberLazyListState(), ManagementSection.available(methods.value)) { opened = it }
            }
        }
        onNodeWithText("Personen und Agenten").assertIsDisplayed().performClick()
        runOnIdle {
            assertThat(opened).isEqualTo(ManagementSection.People)
            methods.value = setOf("users.enrollment.options")
        }
        onNodeWithText("Personen und Agenten").assertDoesNotExist()
        runOnIdle { methods.value = setOf(PERSONAL_AGENT) }
        onNodeWithText("Personen und Agenten").assertIsDisplayed()
    }

    @Test
    fun peopleActionsRespectPrerequisitesForEveryMethodCombination() {
        val standalone = setOf(MANAGEMENT_DIRECTORY, PERSONAL_AGENT)
        val dependent = setOf(MemberInvitation.INVITE, MANAGEMENT_ROLE, MANAGEMENT_NODES, MANAGEMENT_OFFERS, MANAGEMENT_SITES)
        val methods = (standalone + dependent + MemberInvitation.OPTIONS).toList()
        for (mask in 0 until (1 shl methods.size)) {
            val offered = methods.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.toSet()
            val expected = offered.intersect(standalone) + if (MemberInvitation.OPTIONS in offered) offered.intersect(dependent) else emptySet()
            val extra = setOf(MANAGEMENT_ASSIGNMENT, MANAGEMENT_RENAME, MANAGEMENT_MODEL, PERSONAL_DEVICES)
            assertThat(peopleActions(offered + extra)).isEqualTo(expected)
            assertThat(ManagementSection.People in ManagementSection.available(offered + extra)).isEqualTo(expected.isNotEmpty())
        }
    }

    @Test
    fun onlyAvailableStrongBiometricsCanProceed() {
        checkManagementBiometrics(BiometricManager.BIOMETRIC_SUCCESS)
        fun failure(code: Int) = (runCatching { checkManagementBiometrics(code) }.exceptionOrNull() as ManagementBiometricFailure).notice
        assertThat(failure(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED)).isEqualTo(R.string.screen_management_bio_setup)
        assertThat(failure(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE)).isEqualTo(R.string.screen_management_bio_unavailable)
        assertThat(failure(BiometricManager.BIOMETRIC_STATUS_UNKNOWN)).isEqualTo(R.string.screen_management_bio_unavailable)
    }

    @Test
    fun promptFailureDoesNotSuggestCheckingGatewayConnectivity() {
        assertThat(managementPromptError(BiometricPrompt.ERROR_USER_CANCELED)).isEqualTo(R.string.screen_management_bio_cancelled)
        assertThat(managementPromptError(BiometricPrompt.ERROR_NEGATIVE_BUTTON)).isEqualTo(R.string.screen_management_bio_cancelled)
        assertThat(managementPromptError(BiometricPrompt.ERROR_LOCKOUT)).isEqualTo(R.string.screen_management_bio_locked)
        assertThat(managementPromptError(BiometricPrompt.ERROR_LOCKOUT_PERMANENT)).isEqualTo(R.string.screen_management_bio_locked)
        assertThat(managementPromptError(BiometricPrompt.ERROR_NO_BIOMETRICS)).isEqualTo(R.string.screen_management_bio_setup)
        assertThat(managementPromptError(BiometricPrompt.ERROR_HW_UNAVAILABLE)).isEqualTo(R.string.screen_management_bio_unavailable)
    }

    private val request = EnrollmentRow(
        "invite", "member", "guest", "default", "@member:example.org", 4102444800000,
        listOf("operator.approvals", "operator.questions", "operator.read"),
        EnrollmentRow.Applicant("request", "PHONE", "a".repeat(64)),
    )

    @Test
    fun reviewRequiresSeparateConfirmationAndLostAnswerNeverResends() = runAndroidComposeUiTest<ComponentActivity> {
        val actions = mutableListOf<GrantAction>()
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = kotlinx.coroutines.flow.flowOf(Unit)
            override suspend fun read(account: SessionId, offset: Int?) = error("No account read")
            override val grants = object : MatrixGrants {
                override suspend fun reviewer(account: SessionId) = true
                override suspend fun inbox(account: SessionId) = GrantInbox(true, listOf(
                    GrantEntry("a".repeat(32), "@test:example.org", "TABLET", if (GrantAction.Approve in actions) GrantState.Allowed else GrantState.Pending, Long.MAX_VALUE),
                ))
                override suspend fun send(account: SessionId, command: GrantCommand): GrantEntry {
                    actions.add(command.action)
                    if (command.action == GrantAction.Approve) {
                        check(command.body(0).contains("b".repeat(32)))
                        throw java.io.IOException()
                    }
                    check(command.action == GrantAction.Review)
                    return GrantEntry("a".repeat(32), "@test:example.org", "TABLET", GrantState.Pending, Long.MAX_VALUE, "b".repeat(32), 300)
                }
            }
        }
        setContent { ElementTheme { GrantScreen(SessionId("@boss:example.org"), source) {} } }
        onNodeWithText("Lesezugang anfragen").assertDoesNotExist()
        onNodeWithText("Prüfen").performClick()
        onNodeWithText("Abbrechen").performClick()
        runOnIdle { assertThat(actions).containsExactly(GrantAction.Review) }
        onNodeWithText("Prüfen").performClick()
        onNodeWithText("Lesen erlauben").performClick()
        onNodeWithText("Stand unklar", substring = true).assertExists()
        onNodeWithText("Aktualisieren").performClick()
        onNodeWithText("Lesezugang aktiv").assertExists()
        onNodeWithText("Prüfen").assertDoesNotExist()
        runOnIdle { assertThat(actions).containsExactly(GrantAction.Review, GrantAction.Review, GrantAction.Approve).inOrder() }
    }

    @Test
    fun applicantCanOnlyRequestOrWithdrawAndNeverReviews() = runAndroidComposeUiTest<ComponentActivity> {
        val actions = mutableListOf<GrantAction>()
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = kotlinx.coroutines.flow.flowOf(Unit)
            override suspend fun read(account: SessionId, offset: Int?) = error("No account read")
            override val grants = object : MatrixGrants {
                override suspend fun reviewer(account: SessionId) = false
                fun entry() = GrantEntry("a".repeat(32), "@test:example.org", "TABLET", if (actions.size == 1) GrantState.Pending else GrantState.Revoked, Long.MAX_VALUE)
                override suspend fun inbox(account: SessionId) = GrantInbox(false, if (actions.isEmpty()) emptyList() else listOf(entry()))
                override suspend fun send(account: SessionId, command: GrantCommand): GrantEntry {
                    actions.add(command.action)
                    return entry()
                }
            }
        }
        setContent { ElementTheme { GrantScreen(SessionId("@test:example.org"), source) {} } }
        onNodeWithText("Lesezugang anfragen").performClick()
        onNodeWithText("Prüfen").assertDoesNotExist()
        onNodeWithText("Lesezugang anfragen").assertDoesNotExist()
        onNodeWithText("Zurückziehen").performClick()
        onNodeWithText("Zurückgezogen").assertExists()
        runOnIdle { assertThat(actions).containsExactly(GrantAction.Request, GrantAction.Revoke).inOrder() }
    }

    @Test
    fun grantDecoderBindsBothLoginsAndDoesNotAcceptAnotherTargetOrRight() {
        val row = """{"ref":"${"a".repeat(32)}","user":"@test:example.org","device":"MOBILE","right":"accounts_read","state":"pending","remaining_ms":60000}"""
        val box = """{"user":"@boss:example.org","device":"PHONE","review":true,"entries":[$row]}"""
        fun decode(json: String) = decodeGrantInbox(json, "@boss:example.org", "PHONE", 0L, false)
        val entry = decode(box).entries.single()
        listOf(
            box.replace("PHONE", "OLD"), box.replace("boss", "other"), box.replace("MOBILE", "A B"),
            box.replace("test", "boss"), box.replace("true", "false"), box.replace("accounts_read", "admin"),
            box.replace("60000", "0"), box.replace(row, "$row,$row"),
        ).forEach { assertThat(runCatching { decode(it) }.isFailure).isTrue() }
        val command = GrantCommand(GrantAction.Review, entry)
        val review = row.dropLast(1) + ""","confirmation":"${"b".repeat(32)}","grant_seconds":300}"""
        fun checked(json: String) = decodeGrantResult(json, "@boss:example.org", "PHONE", 0L, command)
        assertThat(checked(review).seconds).isEqualTo(300)
        listOf(review.replace("MOBILE", "OTHER"), review.replace("300", "600"), review.replace("test", "other"), row).forEach {
            assertThat(runCatching { checked(it) }.isFailure).isTrue()
        }
        assertThat(runCatching { GrantCommand(GrantAction.Approve, entry).body(1L) }.isFailure).isTrue()
        assertThat(runCatching { GrantCommand(GrantAction.Approve, checked(review)).body(60000L) }.isFailure).isTrue()
    }

    @Test
    fun slowMatrixCleanupCannotShowAccountManagementWhenReturning() = runAndroidComposeUiTest<ComponentActivity> {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = kotlinx.coroutines.flow.flowOf(Unit)
            override suspend fun read(account: SessionId, offset: Int?): MatrixAccounts.Page? = when (++attempts) {
                1 -> MatrixAccounts.Page(android.os.SystemClock.elapsedRealtime() + 120_000L, emptyList(), false)
                2 -> try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                }
                else -> null
            }
        }
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (matrixCheck(SessionId("@first:example.org"), source, null) is MatrixCheck.Allowed) Text("Accounts")
            }
        }
        onNodeWithText("Accounts").assertExists()
        mainClock.advanceTimeBy(31_000)
        try {
            runOnIdle {
                assertThat(attempts).isEqualTo(2)
                owner.lifecycle.currentState = Lifecycle.State.STARTED
            }
            onNodeWithText("Accounts").assertDoesNotExist()
            runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            onNodeWithText("Accounts").assertDoesNotExist()
        } finally {
            release.complete(Unit)
        }
        onNodeWithText("Accounts").assertDoesNotExist()
        runOnIdle { assertThat(attempts).isEqualTo(3) }
    }

    @Test
    fun backgroundAndAccountSwitchCancelMatrixRetriesAndCertificateFailuresStayClosed() = runAndroidComposeUiTest<ComponentActivity> {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val first = SessionId("@first:example.org")
        val other = SessionId("@other:example.org")
        val account = mutableStateOf(first)
        val reads = mutableListOf<SessionId>()
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = kotlinx.coroutines.flow.flowOf(Unit)
            override suspend fun read(account: SessionId, offset: Int?): MatrixAccounts.Page? {
                reads.add(account)
                if (account == other) throw javax.net.ssl.SSLPeerUnverifiedException("Test peer")
                throw java.io.IOException()
            }
        }
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (matrixCheck(account.value, source, null) is MatrixCheck.Allowed) Text("Granted")
            }
        }
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        mainClock.advanceTimeBy(65_000)
        runOnIdle {
            assertThat(reads).containsExactly(first)
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        runOnIdle {
            assertThat(reads).containsExactly(first, first)
            account.value = other
        }
        runOnIdle { assertThat(reads).containsExactly(first, first, other).inOrder() }
        mainClock.advanceTimeBy(180_000)
        onNodeWithText("Granted").assertDoesNotExist()
        runOnIdle { assertThat(reads).containsExactly(first, first, other).inOrder() }
    }

    @Test
    fun matrixAccountListRecoversInPlaceWithoutShowingOldRowsOrRetryingADenial() = runAndroidComposeUiTest<ComponentActivity> {
        var reads = 0
        var closed = 0
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = kotlinx.coroutines.flow.flowOf(Unit)
            override suspend fun read(account: SessionId, offset: Int?): MatrixAccounts.Page? {
                assertThat(offset).isEqualTo(0)
                val who = when (++reads) {
                    1 -> "before"
                    2, 3 -> throw java.io.IOException()
                    4 -> "after"
                    else -> return null
                }
                val entry = MatrixAccounts.Entry("@$who:example.org", locked = false, suspended = false, deactivated = false)
                return MatrixAccounts.Page(android.os.SystemClock.elapsedRealtime() + 45_000L, listOf(entry), false)
            }
        }
        setContent { ElementTheme { MatrixAccountsScreen(SessionId("@first:example.org"), source) { closed++ } } }
        onNodeWithText("@before:example.org").assertExists()
        mainClock.advanceTimeBy(31_000)
        onNodeWithText("@before:example.org").assertDoesNotExist()
        onNodeWithText("Konten nicht verfügbar").assertExists()
        mainClock.advanceTimeBy(18_000)
        runOnIdle {
            assertThat(reads).isEqualTo(3)
            assertThat(closed).isEqualTo(0)
        }
        mainClock.advanceTimeBy(2_000)
        onNodeWithText("@after:example.org").assertExists()
        mainClock.advanceTimeBy(180_000)
        onNodeWithText("@after:example.org").assertDoesNotExist()
        runOnIdle {
            assertThat(reads).isEqualTo(5)
            assertThat(closed).isEqualTo(1)
        }
    }

    @Test
    fun matrixOfferRecoversOnHomeButNeverRetriesAnInvalidReply() = runAndroidComposeUiTest<ComponentActivity> {
        var reads = 0
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = kotlinx.coroutines.flow.flowOf(Unit)
            override suspend fun read(account: SessionId, offset: Int?): MatrixAccounts.Page {
                assertThat(offset).isNull()
                return when (++reads) {
                    1 -> throw java.io.IOException()
                    2 -> MatrixAccounts.Page(android.os.SystemClock.elapsedRealtime() + 45_000L, emptyList(), false)
                    else -> throw IllegalArgumentException("Invalid response")
                }
            }
        }
        setContent {
            if (matrixCheck(SessionId("@first:example.org"), source, null) is MatrixCheck.Allowed) Text("Granted")
        }
        onNodeWithText("Granted").assertDoesNotExist()
        mainClock.advanceTimeBy(6_000)
        onNodeWithText("Granted").assertExists()
        mainClock.advanceTimeBy(180_000)
        onNodeWithText("Granted").assertDoesNotExist()
        runOnIdle { assertThat(reads).isEqualTo(3) }
    }

    @Test
    fun slowMatrixRefreshCannotExtendAnExpiringPage() = runAndroidComposeUiTest<ComponentActivity> {
        val pending = CompletableDeferred<MatrixAccounts.Page?>()
        var reads = 0
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = kotlinx.coroutines.flow.flowOf(Unit)
            override suspend fun read(account: SessionId, offset: Int?): MatrixAccounts.Page? {
                if (++reads > 1) return pending.await()
                val row = MatrixAccounts.Entry("@private:example.org", locked = false, suspended = false, deactivated = false)
                return MatrixAccounts.Page(android.os.SystemClock.elapsedRealtime() + 32_000L, listOf(row), false)
            }
        }
        setContent { ElementTheme { MatrixAccountsScreen(SessionId("@first:example.org"), source) {} } }
        onNodeWithText("@private:example.org").assertExists()
        mainClock.advanceTimeBy(33_000)
        onNodeWithText("@private:example.org").assertDoesNotExist()
        runOnIdle {
            assertThat(reads).isEqualTo(2)
            pending.complete(null)
        }
    }

    @Test
    fun matrixDenialClosesTheConsoleButAnOutageOnlyHidesData() = runAndroidComposeUiTest<ComponentActivity> {
        val events = kotlinx.coroutines.flow.MutableStateFlow(0)
        var closed = 0
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = events.map { Unit }
            override suspend fun read(account: SessionId, offset: Int?): MatrixAccounts.Page? {
                if (events.value == 1) throw java.io.IOException()
                if (events.value == 3) return null
                val entry = MatrixAccounts.Entry("@one:example.org", locked = false, suspended = false, deactivated = false)
                return MatrixAccounts.Page(android.os.SystemClock.elapsedRealtime() + 40_000L, listOf(entry), false)
            }
        }
        setContent {
            ElementTheme { MatrixAccountsScreen(SessionId("@first:example.org"), source) { closed++ } }
        }
        onNodeWithText("@one:example.org").assertExists()
        runOnIdle { events.value = 1 }
        onNodeWithText("@one:example.org").assertDoesNotExist()
        runOnIdle {
            assertThat(closed).isEqualTo(0)
            events.value = 2
        }
        onNodeWithText("@one:example.org").assertExists()
        runOnIdle { events.value = 3 }
        onNodeWithText("@one:example.org").assertDoesNotExist()
        runOnIdle { assertThat(closed).isEqualTo(1) }
    }

    @Test
    fun matrixAccountDetailsDisappearWhenPausedOrRevokedAndCannotCrossAccounts() = runAndroidComposeUiTest<ComponentActivity> {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val account = mutableStateOf(SessionId("@first:example.org"))
        val signals = kotlinx.coroutines.flow.MutableStateFlow(0)
        val reply = CompletableDeferred<MatrixAccounts.Page?>()
        var probes = 0
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = signals.map { Unit }
            override suspend fun read(account: SessionId, offset: Int?): MatrixAccounts.Page? {
                check(offset == 0)
                probes++
                if (account.value != "@first:example.org") return null
                if (signals.value != 0) return reply.await()
                val row = MatrixAccounts.Entry("@private:example.org", locked = true, suspended = false, deactivated = false)
                return MatrixAccounts.Page(android.os.SystemClock.elapsedRealtime() + 40_000L, listOf(row), false)
            }
        }
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                ElementTheme { MatrixAccountsScreen(account.value, source) {} }
            }
        }
        onNodeWithText("@private:example.org").assertExists()
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        onNodeWithText("@private:example.org").assertDoesNotExist()
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        onNodeWithText("@private:example.org").assertExists()
        runOnIdle { signals.value++ }
        onNodeWithText("@private:example.org").assertDoesNotExist()
        runOnIdle { reply.complete(null) }
        onNodeWithText("@private:example.org").assertDoesNotExist()
        runOnIdle { signals.value = 0 }
        onNodeWithText("@private:example.org").assertExists()
        runOnIdle { account.value = SessionId("@second:example.org") }
        onNodeWithText("@private:example.org").assertDoesNotExist()
        runOnIdle { assertThat(probes).isEqualTo(5) }
    }

    @Test
    fun managementHintDistinguishesSuspensionPendingAndDenied() = runAndroidComposeUiTest<ComponentActivity> {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val reply = CompletableDeferred<Set<ManagementSection>>()
        var probes = 0
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val result = rememberManagementSections(SessionId("@first:example.org"), false) { check ->
                    check()
                    if (++probes == 1) setOf(ManagementSection.Gateway) else reply.await()
                }
                Text(when {
                    result == null -> "pending"
                    result.isEmpty() -> "denied"
                    else -> "allowed"
                })
            }
        }
        onNodeWithText("allowed").assertExists()
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        onNodeWithText("pending").assertExists()
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        onNodeWithText("pending").assertExists()
        runOnIdle { reply.complete(emptySet()) }
        onNodeWithText("denied").assertExists()
    }

    @Test
    fun managementHintRecoversFromOfflineStartWithoutResuming() = runAndroidComposeUiTest<ComponentActivity> {
        var attempts = 0
        setContent {
            val sections = rememberManagementSections(SessionId("@first:example.org"), false) { check ->
                check()
                attempts++
                if (attempts == 1) throw java.io.IOException()
                setOf(ManagementSection.Gateway)
            }
            if (ManagementSection.Gateway in sections.orEmpty()) Text("Administration")
        }
        onNodeWithText("Administration").assertDoesNotExist()
        mainClock.advanceTimeBy(6_000)
        onNodeWithText("Administration").assertExists()
        runOnIdle { assertThat(attempts).isEqualTo(2) }
    }

    @Test
    fun managementRechecksALateGatewayOnTheSameScreenButStopsAfterDenial() = runAndroidComposeUiTest<ComponentActivity> {
        var attempts = 0
        setContent {
            val result = rememberManagementSections(SessionId("@first:example.org"), false) { check ->
                check()
                when (++attempts) {
                    1, 2, 3 -> throw java.io.IOException()
                    4 -> setOf(ManagementSection.Gateway)
                    else -> emptySet()
                }
            }
            if (ManagementSection.Gateway in result.orEmpty()) Text("Administration")
        }
        mainClock.advanceTimeBy(79_000)
        onNodeWithText("Administration").assertDoesNotExist()
        runOnIdle { assertThat(attempts).isEqualTo(3) }
        mainClock.advanceTimeBy(2_000)
        onNodeWithText("Administration").assertExists()
        runOnIdle { assertThat(attempts).isEqualTo(4) }
        mainClock.advanceTimeBy(61_000)
        onNodeWithText("Administration").assertDoesNotExist()
        mainClock.advanceTimeBy(180_000)
        runOnIdle { assertThat(attempts).isEqualTo(5) }
    }

    @Test
    fun managementHintRechecksAfterUnlockAndImmediatelyDropsPreviousOffer() = runAndroidComposeUiTest<ComponentActivity> {
        val changes = kotlinx.coroutines.flow.MutableStateFlow(0)
        val events = changes.map { Unit }
        var attempts = 0
        setContent {
            val sections = rememberManagementSections(SessionId("@first:example.org"), false, events) { check ->
                check()
                attempts++
                when (changes.value) {
                    0 -> emptySet()
                    1 -> setOf(ManagementSection.Gateway)
                    2 -> kotlinx.coroutines.awaitCancellation()
                    else -> error("Gateway declined operator request")
                }
            }
            if (ManagementSection.Gateway in sections.orEmpty()) Text("Administration")
        }
        onNodeWithText("Administration").assertDoesNotExist()
        runOnIdle { changes.value = 1 }
        onNodeWithText("Administration").assertExists()
        runOnIdle { changes.value = 2 }
        onNodeWithText("Administration").assertDoesNotExist()
        runOnIdle { changes.value = 3 }
        mainClock.advanceTimeBy(65_000)
        onNodeWithText("Administration").assertDoesNotExist()
        runOnIdle { assertThat(attempts).isEqualTo(4) }
    }

    @Test
    fun managementHintLimitsTimeoutRetriesAndStopsInBackground() = runAndroidComposeUiTest<ComponentActivity> {
        var attempts = 0
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val sections = rememberManagementSections(SessionId("@first:example.org"), false) { check ->
                    check()
                    attempts++
                    if (attempts == 1) kotlinx.coroutines.withTimeout(20_000L) { kotlinx.coroutines.awaitCancellation() }
                    kotlinx.coroutines.awaitCancellation()
                }
                if (ManagementSection.Gateway in sections.orEmpty()) Text("Administration")
            }
        }
        mainClock.advanceTimeBy(120_000)
        onNodeWithText("Administration").assertDoesNotExist()
        runOnIdle {
            assertThat(attempts).isEqualTo(3)
            owner.lifecycle.currentState = Lifecycle.State.STARTED
        }
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        mainClock.advanceTimeBy(26_000)
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        mainClock.advanceTimeBy(65_000)
        runOnIdle { assertThat(attempts).isEqualTo(4) }
    }

    @Test
    fun slowTransportCleanupCannotKeepTheOldManagementOfferOnResume() = runAndroidComposeUiTest<ComponentActivity> {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val sections = rememberManagementSections(SessionId("@first:example.org"), false) { check ->
                    check()
                    when (++attempts) {
                        1 -> setOf(ManagementSection.People)
                        2 -> try {
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                        }
                        else -> emptySet()
                    }
                }
                if (ManagementSection.People in sections.orEmpty()) Text("Administration")
            }
        }
        onNodeWithText("Administration").assertExists()
        mainClock.advanceTimeBy(61_000)
        try {
            runOnIdle {
                assertThat(attempts).isEqualTo(2)
                owner.lifecycle.currentState = Lifecycle.State.STARTED
            }
            onNodeWithText("Administration").assertDoesNotExist()
            runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            onNodeWithText("Administration").assertDoesNotExist()
        } finally {
            release.complete(Unit)
        }
        onNodeWithText("Administration").assertDoesNotExist()
        runOnIdle { assertThat(attempts).isEqualTo(3) }
    }

    @Test
    fun managementHintClearsOnAccountChangeBackgroundAndRevokedAccess() = runAndroidComposeUiTest<ComponentActivity> {
        val first = SessionId("@first:example.org")
        val second = SessionId("@second:example.org")
        val account = mutableStateOf(first)
        val delayed = CompletableDeferred<Boolean>()
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        var allowed = true
        var checks = 0
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val current = account.value
                val visible = rememberManagementSections(current, false) { check ->
                    checks++
                    check()
                    val granted = if (current == first) allowed else delayed.await()
                    if (granted) setOf(ManagementSection.Gateway) else emptySet()
                }
                if (ManagementSection.Gateway in visible.orEmpty()) Text("Administration")
            }
        }
        onNodeWithText("Administration").assertExists()
        runOnIdle { account.value = second }
        onNodeWithText("Administration").assertDoesNotExist()
        runOnIdle { account.value = first }
        onNodeWithText("Administration").assertExists()
        runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        onNodeWithText("Administration").assertDoesNotExist()
        runOnIdle {
            delayed.complete(true)
            allowed = false
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        onNodeWithText("Administration").assertDoesNotExist()
        runOnIdle { assertThat(checks).isEqualTo(4) }
    }

    @Test
    fun showsCurrentAndInitialNameForTheSameAgent() = runAndroidComposeUiTest<ComponentActivity> {
        val original = AgentProposal("Sky", "personal-" + "c".repeat(32))
        val checked = AgentReceipt(original, AgentReceipt.State.Configured, currentName = "Atlas")
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentResult(checked) }
            }
        }
        for (label in listOf("Atlas", "Name bei der Einrichtung", "Sky", original.id)) {
            onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun personalPairingIsOptionalAndReviewedBeforeCreatingAnAgent() = runAndroidComposeUiTest<ComponentActivity> {
        val form = PersonalAgentForm(null)
        val label = "Angebotene Geräte übernehmen und zugewiesene Nodes koppeln"
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentFields(form) }
            }
        }
        onNode(hasSetTextAction()).performTextReplacement("Sky")
        onNode(isToggleable()).performScrollTo().assertIsOff().performClick().assertIsOn()
        onNodeWithText("Einrichtung prüfen").performScrollTo().performClick()
        onNode(isToggleable()).assertIsNotEnabled()
        runOnIdle {
            assertThat(form.draft.getCompleted()).isEqualTo(AgentDraft("Sky", pairing = true))
            form.proposal = AgentProposal("Sky", "personal-" + "d".repeat(32), pairing = true)
        }
        onNode(hasText(label) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText("Lesezugriff (erforderlich)") and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        runOnIdle { assertThat(form.confirm.isCompleted).isFalse() }
    }

    @Test
    fun setupShowsTheExactRoleAndAllowsCancellingOnSmallScreens() = runAndroidComposeUiTest<ComponentActivity> {
        val form = PersonalAgentForm(null)
        val proposal = AgentProposal("Sky", "personal-" + "d".repeat(32))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { AgentFields(form) }
            }
        }
        onNode(hasSetTextAction()).performTextReplacement("Sky")
        onNodeWithText("Einrichtung prüfen").performScrollTo().performClick()
        runOnIdle {
            assertThat(form.draft.getCompleted()).isEqualTo(AgentDraft("Sky", pairing = false))
            form.proposal = proposal
        }
        onNode(hasText(proposal.id) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle {
            assertThat(form.confirm.isCompleted).isTrue()
            assertThat(form.confirm.complete(true)).isFalse()
        }
    }

    @Test
    fun ownerCanOnlyRemoveExistingAccessForReadOnlyMember() = runAndroidComposeUiTest<ComponentActivity> {
        val person = MemberRole("member", "Mira", listOf("operator.read"), ExistingMember("member-1", "Kim", "review"))
        val form = NodeDirectory(person, listOf(AssignedNode("a".repeat(64), 2000000000000, ProfileBinding.Linked)))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { NodeDirectoryFields(form) }
            }
        }
        onNode(hasSetTextAction()).assertDoesNotExist()
        onNodeWithText("Zuweisung prüfen").assertDoesNotExist()
        onNodeWithText("Entzug der Einrichtungsfreigabe prüfen").assertExists()
        onNodeWithText("Aufheben der Zuordnung prüfen").performScrollTo().performClick()
        runOnIdle { assertThat(form.select.getCompleted()?.action).isEqualTo(NodeAction.Unlink) }
    }

    @Test
    fun nodeAssignmentKeepsTheShortCodeOutOfTheFingerprintAndAllowsCancel() = runAndroidComposeUiTest<ComponentActivity> {
        val person = MemberRole("member", "Mira", listOf("operator.read", MatrixOperatorConnection.PERSONAL_PAIRING), ExistingMember("member-1", "Kim", "review"))
        val id = "abcd1234".repeat(8)
        val form = NodeDirectory(person, emptyList())
        val plan = NodeConfirmation(person, NodeChoice(id, NodeAction.Assign), "token", 2000000000000, true)
        val reviewing = mutableStateOf(false)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (reviewing.value) NodeConfirmationFields(plan) else NodeDirectoryFields(form)
                }
            }
        }
        onNode(hasSetTextAction()).performTextReplacement("12345678")
        onNodeWithText("Zuweisung prüfen").assertIsNotEnabled()
        onNode(hasSetTextAction()).performTextReplacement(id.chunked(8).joinToString(" "))
        onNodeWithText("Zuweisung prüfen").performScrollTo().performClick()
        runOnIdle {
            assertThat(form.select.isCompleted).isTrue()
            reviewing.value = true
        }
        onNodeWithText(id.chunked(8).joinToString(" ")).performScrollTo().assertIsDisplayed()
        onNodeWithText("Abbrechen").performScrollTo().performClick()
        runOnIdle { assertThat(plan.approve.getCompleted()).isFalse() }
    }

    @Test
    fun memberDeviceOfferShowsRecipientAndRequiresConfirmation() = runAndroidComposeUiTest<ComponentActivity> {
        val user = MemberRole("member", "Mira", listOf("operator.read", MatrixOperatorConnection.PERSONAL_PAIRING), ExistingMember("member-1", "Kim", "review"))
        val device = DeviceOffer("lamp", "Leselampe", "light", "Demo", agentGrants = setOf(AgentGrant.Read))
        val form = OfferSelection(user, listOf(OfferChoice(device, "token", false)))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { OfferSelectionFields(form) }
            }
        }
        onNodeWithText("Gerät anbieten").performScrollTo().performClick()
        for (label in listOf("member-1", "Kim", "Mira", "Leselampe")) {
            onNode(hasText(label) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(form.select.isCompleted).isFalse() }
        onNodeWithText("Gerät anbieten").performScrollTo().performClick()
        onNode(hasText("Anbieten") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(form.select.isCompleted).isTrue() }
    }

    @Test
    fun creatingReaderIsSeparateFromAssigningIt() = runAndroidComposeUiTest<ComponentActivity> {
        val user = MemberRole("member", "main", listOf("operator.read", "operator.pairing.personal"), ExistingMember("member-1", "Example", "review"))
        val reader = MemberRole("reader", "main", listOf("operator.read"))
        val form = RoleSelection(user, emptyList(), reader)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { RoleSelectionFields(form) }
            }
        }
        onNodeWithText("Leserolle prüfen").performScrollTo().performClick()
        onNode(hasText("Leserolle anlegen?") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(form.select.isCompleted).isFalse() }
        onNodeWithText("Leserolle prüfen").performScrollTo().performClick()
        onNode(hasText("Nur Rolle anlegen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(form.select.isCompleted).isTrue() }
    }

    @Test
    fun roleChangeRequiresConfirmationAndShowsBothRoles() = runAndroidComposeUiTest<ComponentActivity> {
        val user = MemberRole("member", "main", listOf("operator.read"), ExistingMember("member-1", "Example", "review"))
        val form = RoleSelection(user, listOf(MemberRole("helper", "main", listOf("operator.read", "operator.questions"))))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { RoleSelectionFields(form) }
            }
        }
        onNodeWithText("Änderung prüfen").performScrollTo().performClick()
        for (label in listOf("member-1", "member", "helper")) {
            onNode(hasText(label) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(form.select.isCompleted).isFalse() }
        onNodeWithText("Änderung prüfen").performScrollTo().performClick()
        onNode(hasText("Rolle ändern") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(form.select.isCompleted).isTrue() }
    }

    @Test
    fun suspendedDeviceShowsNoActiveAccessDuringWithdrawal() = runAndroidComposeUiTest<ComponentActivity> {
        val rows = listOf(true, false).map { active ->
            EnrolledOperator(
                if (active) "first" else "second", "member", "Example", (if (active) "e" else "f").repeat(64),
                "reader", "main", listOf("operator.read"), activated = active, suspended = true,
            )
        }
        val review = DeviceReview(rows)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { PersonalDeviceFields(review) }
            }
        }
        val stored = "Profil gesperrt. Der Gerätezugang"
        onNodeWithText(stored, substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Profil gesperrt. Die Anmeldung", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Gerätezugang erteilt").assertDoesNotExist()
        onNodeWithText("Chatfreigabe prüfen").assertDoesNotExist()
        onNodeWithText("Koppeln erlauben").assertDoesNotExist()
        onAllNodesWithText("Gespeicherte Gerätefreigabe").assertCountEquals(2)
        onAllNodesWithText("Zugang entziehen")[0].performScrollTo().performClick()
        onNode(hasText(stored, substring = true) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isFalse() }
    }

    @Test
    fun lostPhoneReviewDistinguishesTheSelectedOperatorFromTheMatrixSession() = runAndroidComposeUiTest<ComponentActivity> {
        val first = EnrolledOperator("one", "member", "Example", "e".repeat(64), "reader", "main", listOf("operator.read"), true)
        val second = EnrolledOperator(
            "two", "member", "Example", "f".repeat(64), "reader", "main", listOf("operator.read"), true,
            firstLoginPending = true,
        )
        val review = DeviceReview(listOf(first, second))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { PersonalDeviceFields(review) }
            }
        }
        onNodeWithText("Erste Anmeldung mit dem Gerätezugang", substring = true).performScrollTo().assertIsDisplayed()
        onAllNodes(hasText("Zugang entziehen"))[1].performScrollTo().performClick()
        onNode(hasText(second.operator.chunked(8).joinToString(" ")) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText(first.operator.chunked(8).joinToString(" ")) and hasAnyAncestor(isDialog())).assertDoesNotExist()
        onNode(hasText("Matrix-Sitzung", substring = true) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isFalse() }
        onAllNodes(hasText("Zugang entziehen"))[0].performScrollTo().performClick()
        onNode(hasText(first.operator.chunked(8).joinToString(" ")) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText("Zugang entziehen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isTrue() }
        val decision = review.choice.await()
        assertThat(decision?.row).isEqualTo(first)
        assertThat(decision?.action).isEqualTo(DeviceAction.Revoke)
    }

    @Test
    fun pairingInboxShowsOnlyPendingDevicesAndConfirmsTheSameFingerprint() = runAndroidComposeUiTest<ComponentActivity> {
        val other = EnrolledOperator("other", "member", "Hidden", "d".repeat(64), "reader", "main", listOf("operator.read"), true)
        val row = EnrolledOperator(
            "review", "member", "Example", "e".repeat(64), "helper", "main", listOf("operator.read"), true,
            pairingRequestedUntil = System.currentTimeMillis() + 90_000L,
        )
        val review = DeviceReview(listOf(other, row), requestsOnly = true)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { PersonalDeviceFields(review) }
            }
        }
        onNodeWithText("Hidden").assertDoesNotExist()
        onNodeWithText("Telefon angemeldet. Kopplungsrecht noch offen.").assertExists()
        onNodeWithText("Gerätezugang erteilt").assertDoesNotExist()
        onNodeWithText("Zugang entziehen").assertDoesNotExist()
        onNodeWithText("Anfrage ablehnen").performScrollTo().performClick()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isFalse() }
        onNodeWithText("Koppeln erlauben").performScrollTo().performClick()
        onNode(hasText(row.operator.chunked(8).joinToString(" ")) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText("Koppeln erlauben") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isTrue() }
        val answer = review.choice.await()
        assertThat(answer?.row).isEqualTo(row)
        assertThat(answer?.action).isEqualTo(DeviceAction.AllowPairing)
    }

    @Test
    fun restrictedChatShowsBothPermissionLimitsAndRequiresExplicitApproval() = runAndroidComposeUiTest<ComponentActivity> {
        val row = EnrolledOperator(
            "review", "member", "Example", "e".repeat(64), "original", "main",
            listOf("operator.read", "operator.pairing.personal"), true, true, "reader", limitedScopes = listOf("operator.read"),
        )
        val review = DeviceReview(listOf(row))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { PersonalDeviceFields(review) }
            }
        }
        onNodeWithText("Chatfreigabe prüfen").performScrollTo().performClick()
        for (label in listOf("Gespeicherte Gerätefreigabe", "reader", "Durch die aktuelle Rolle begrenzt auf")) {
            onNode(hasText(label) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        runOnIdle { assertThat(review.choice.isCompleted).isFalse() }
        onNode(hasText("Nur Chat freigeben") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isTrue() }
    }

    @Test
    fun changingAnAgentNamesBothTargetsAndRequiresAnotherConfirmationAfterCancel() = runAndroidComposeUiTest<ComponentActivity> {
        val row = EnrolledOperator(
            "review", "member", "Example", "e".repeat(64), "reader", "main", listOf("operator.read"), true,
            assignmentChanged = true, confirmChatRole = "alternate", confirmAgentId = "another",
        )
        val review = DeviceReview(listOf(row))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { PersonalDeviceFields(review) }
            }
        }
        onNodeWithText("Chatfreigabe prüfen").assertDoesNotExist()
        onNodeWithText("Agentenwechsel prüfen").performScrollTo().performClick()
        for (label in listOf("main", "another", "alternate", row.operator.chunked(8).joinToString(" "))) {
            onNode(hasText(label) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isFalse() }
        onNodeWithText("Agentenwechsel prüfen").performScrollTo().performClick()
        onNode(hasText("Neuen Agenten freigeben") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isTrue() }
        val decision = review.choice.await()
        assertThat(decision?.action).isEqualTo(DeviceAction.ConfirmAgent)
        assertThat(decision?.row).isEqualTo(row)
    }

    @Test
    fun restoringPersonalChatIsSeparateFromRevokingAndShowsTheRoleAndDevice() = runAndroidComposeUiTest<ComponentActivity> {
        val row = EnrolledOperator("review", "member", "Example", "e".repeat(64), "reader", "main", listOf("operator.read"), true, true, "helper")
        val review = DeviceReview(listOf(row))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { PersonalDeviceFields(review) }
            }
        }
        onNodeWithText("Chatfreigabe prüfen").performScrollTo().performClick()
        for (label in listOf(row.operator.chunked(8).joinToString(" "), "reader", "helper")) {
            onNode(hasText(label) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isFalse() }
        onNodeWithText("Chatfreigabe prüfen").performScrollTo().performClick()
        onNode(hasText("Chat freigeben") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isTrue() }
    }

    @Test
    fun lostRevocationReplyOffersOnlyReadbackOrDismissal() = runAndroidComposeUiTest<ComponentActivity> {
        var checked = 0
        var dismissed = 0
        setContent {
            ElementTheme {
                Column { RevocationCheckFields(check = { checked++ }, dismiss = { dismissed++ }) }
            }
        }
        onNodeWithText("Zugang entziehen").assertDoesNotExist()
        onNodeWithText("Entzug prüfen").performClick()
        runOnIdle {
            assertThat(checked).isEqualTo(1)
            assertThat(dismissed).isEqualTo(0)
        }
        onNodeWithText("Schließen").performClick()
        runOnIdle {
            assertThat(dismissed).isEqualTo(1)
            assertThat(checked).isEqualTo(1)
        }
    }

    @Test
    fun withdrawalBeforeActivationKeepsTheProfileAndUsesTheReviewedDevice() = runAndroidComposeUiTest<ComponentActivity> {
        val row = EnrolledOperator("review", "member", "Example", "e".repeat(64), "reader", "main", listOf("operator.read"), false)
        val review = DeviceReview(listOf(row), scoped = true)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { PersonalDeviceFields(review) }
            }
        }
        onNodeWithText("Bestätigt, Aktivierung steht aus").performScrollTo().assertIsDisplayed()
        onNodeWithText("Zugang entziehen").assertDoesNotExist()
        onNodeWithText("Freigabe zurücknehmen").performScrollTo().performClick()
        onNode(hasText("Profil und andere Geräte bleiben erhalten.", substring = true) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isFalse() }
        onNodeWithText("Freigabe zurücknehmen").performScrollTo().performClick()
        onNode(hasText("Freigabe zurücknehmen") and hasAnyAncestor(isDialog())).performClick()
        val decision = checkNotNull(review.choice.await())
        assertThat(decision.action).isEqualTo(DeviceAction.Revoke)
        assertThat(decision.row).isSameInstanceAs(row)
    }

    @Test
    fun personalDeviceRequiresASecondConfirmationForTheSelectedFingerprint() = runAndroidComposeUiTest<ComponentActivity> {
        val row = EnrolledOperator("review", "member", "Example", "d".repeat(64), "reader", "main", listOf("operator.read"), true)
        val review = DeviceReview(listOf(row))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { PersonalDeviceFields(review) }
            }
        }
        onNodeWithText("Zugang entziehen").performScrollTo().performClick()
        onNode(hasText(row.operator.chunked(8).joinToString(" ")) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isFalse() }
        onNodeWithText("Zugang entziehen").performScrollTo().performClick()
        onNode(hasText("Zugang entziehen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(review.choice.isCompleted).isTrue() }
    }

    @Test
    fun expiredInvitationKeepsOnlyTheAuthorizedReviewEntryPoint() = runAndroidComposeUiTest<ComponentActivity> {
        val receipt = mutableStateOf<Any?>(Any())
        val draft = request.copy(applicant = null, assignment = EnrollmentRow.Assignment("Example", "main"))
        var checked = 0
        setContent {
            ElementTheme {
                ManagementSnapshotExpiry(receipt.value) { receipt.value = null }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MemberInvitationProgress(draft.takeIf { receipt.value != null }, null, true) { checked++ }
                }
            }
        }
        mainClock.advanceTimeBy(40_000L)
        onNodeWithText("Example").performScrollTo().assertIsDisplayed()
        runOnIdle { receipt.value = Any() }
        waitForIdle()
        mainClock.advanceTimeBy(30_000L)
        onNodeWithText("@member:example.org").performScrollTo().assertIsDisplayed()
        mainClock.advanceTimeBy(31_000L)
        onNodeWithText("Example").assertDoesNotExist()
        onNodeWithText("@member:example.org").assertDoesNotExist()
        assertThat(checked).isEqualTo(0)
        onNodeWithText("Einrichtung fortsetzen").performScrollTo().performClick()
        runOnIdle { assertThat(checked).isEqualTo(1) }
    }

    @Test
    fun continueSetupNeedsInboxAccessAndDoesNotConfirmAnAction() = runAndroidComposeUiTest<ComponentActivity> {
        val available = mutableStateOf(false)
        val draft = request.copy(applicant = null, assignment = EnrollmentRow.Assignment("Example", "main"))
        var checked = 0
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MemberInvitationProgress(draft, null, available.value) { checked++ }
                }
            }
        }
        onNodeWithText("Einrichtung fortsetzen").assertDoesNotExist()
        runOnIdle { available.value = true }
        onNodeWithText("@member:example.org").performScrollTo().assertIsDisplayed()
        onNodeWithText("Einrichtung fortsetzen").performScrollTo().performClick()
        onNodeWithText("Anmeldung erlauben").assertDoesNotExist()
        onNodeWithText("Einladung zurückziehen").assertDoesNotExist()
        runOnIdle { assertThat(checked).isEqualTo(1) }
    }

    @Test
    fun permissionsStartAtReadOnlyAndCancellationSendsNothing() = runAndroidComposeUiTest<ComponentActivity> {
        val sent = mutableListOf<EnrollmentDecision>()
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ReviewRow(request, true) { sent.add(it) } }
            }
        }
        onNodeWithText("@member:example.org").performScrollTo().assertIsDisplayed()
        onNodeWithText("PHONE").performScrollTo().assertIsDisplayed()
        onNodeWithText("Gleiche vor der Freigabe Konto und Gerätefingerabdruck mit der Person ab.").performScrollTo().assertIsDisplayed()
        onNodeWithText("a".repeat(64)).performScrollTo().assertIsDisplayed()
        val boxes = onAllNodes(isToggleable())
        boxes[0].assertIsOff()
        boxes[1].assertIsOff().performScrollTo().performClick()
        boxes[2].assertIsOn()
        onNodeWithText("Anmeldung ablehnen").performScrollTo().performClick()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(sent).isEmpty() }
        onNodeWithText("Anmeldung erlauben").performScrollTo().performClick()
        onNode(hasText("Bestätigen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(sent).containsExactly(EnrollmentDecision.Approve(setOf("operator.questions", "operator.read"))) }
    }

    @Test
    fun removalNeedsSeparateConfirmationAndNamesTheAffectedProfile() = runAndroidComposeUiTest<ComponentActivity> {
        val sent = mutableListOf<EnrollmentDecision>()
        val draft = request.copy(applicant = null, discardReviewId = "review", assignment = EnrollmentRow.Assignment("Test User", "main"))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ReviewRow(draft, true) { sent.add(it) } }
            }
        }
        onNodeWithText("Gleiche vor der Freigabe Konto und Gerätefingerabdruck mit der Person ab.").assertDoesNotExist()
        onNodeWithText("Einladung zurückziehen").performScrollTo().performClick()
        onNodeWithText("Das OpenClaw-Profil bleibt erhalten.").performScrollTo().assertIsDisplayed()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        onNodeWithText("Zurückziehen und neues Profil entfernen").performScrollTo().performClick()
        onNode(hasText("Test User") and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(sent).isEmpty() }
        onNodeWithText("Zurückziehen und neues Profil entfernen").performScrollTo().performClick()
        onNode(hasText("Profil entfernen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(sent).containsExactly(EnrollmentDecision.Discard) }
    }

    @Test
    fun comparisonAndRoomJoinDoNotRequireWithdrawal() = runAndroidComposeUiTest<ComponentActivity> {
        val offer = EnrollmentRow.RoomOffer("review", "!room:example.org")
        val row = mutableStateOf(request.copy(applicant = null, room = offer, assignment = EnrollmentRow.Assignment("Guest", "main")))
        val sent = mutableListOf<EnrollmentDecision>()
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ReviewRow(row.value, false) { sent.add(it) } }
            }
        }
        onNodeWithText("Chat-Einladung annehmen").performScrollTo().performClick()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        onNodeWithText("Einladung zurückziehen").assertDoesNotExist()
        onNodeWithText("Anmeldung erlauben").assertDoesNotExist()
        runOnIdle {
            row.value = row.value.copy(room = offer.copy(comparison = EnrollmentRow.Comparison("PHONE", listOf("1000", "2345", "3456"), emptyList())))
        }
        onNodeWithText("Chat-Einladung annehmen").assertDoesNotExist()
        onNodeWithText("Einladung zurückziehen").assertDoesNotExist()
        onNodeWithText("Stimmt überein").performScrollTo().performClick()
        onNode(hasText("Bestätigen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(sent).containsExactly(EnrollmentDecision.Compare(true)) }
    }

    @Test
    fun lateComparisonReplacesTheHintButNeverOffersApprovalWithoutAnApplicant() = runAndroidComposeUiTest<ComponentActivity> {
        val status = mutableStateOf(EnrollmentRow.Status.Pending)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val row = request.copy(
                        applicant = null,
                        assignment = EnrollmentRow.Assignment("Guest", "main"),
                        verification = EnrollmentRow.Verification("NEW", status.value),
                    )
                    ReviewRow(row, true) { error("Unexpected action") }
                }
            }
        }
        onNodeWithText("Matrix hat den Abschluss noch nicht bestätigt", substring = true).performScrollTo()
        runOnIdle { status.value = EnrollmentRow.Status.Complete }
        onNodeWithText("Matrix hat den Vergleich bestätigt", substring = true).performScrollTo()
        onNodeWithText("Matrix hat den Abschluss noch nicht bestätigt", substring = true).assertDoesNotExist()
        onNodeWithText("Anmeldung erlauben").assertDoesNotExist()
        onNodeWithText("Stimmt überein").assertDoesNotExist()
        runOnIdle { status.value = EnrollmentRow.Status.Failed }
        onNodeWithText("Die Matrix-Verifizierung ist fehlgeschlagen", substring = true).performScrollTo()
        onNodeWithText("Matrix hat den Vergleich bestätigt", substring = true).assertDoesNotExist()
        onNodeWithText("Anmeldung erlauben").assertDoesNotExist()
    }

    @Test
    fun invitationCannotApproveAnAbsentApplicant() = runAndroidComposeUiTest<ComponentActivity> {
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ReviewRow(request.copy(applicant = null), true) { error("Unexpected action") }
                }
            }
        }
        onNodeWithText("Einladung zurückziehen").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Anmeldung erlauben").assertCountEquals(0)
        onAllNodesWithText("Anmeldung ablehnen").assertCountEquals(0)
        onAllNodesWithText("Zurückziehen und neues Profil entfernen").assertCountEquals(0)
    }

    @Test
    fun manualInvitationShowsTheWarningOnlyForTheReviewedAgent() = runAndroidComposeUiTest<ComponentActivity> {
        val id = "personal-" + "c".repeat(32)
        val role = MemberRole("$id-read", id, listOf("operator.read"))
        val other = role.copy(name = "Sky", agent = "main")
        val receipt = AgentReceipt(AgentProposal("Sky", id, true), AgentReceipt.State.Unconfirmed)
        val form = MemberForm("default", listOf(other, role), lastSetup = receipt)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form) }
            }
        }
        val warning = "Deine letzte Einrichtung dieses Agenten ist unbestätigt."
        onNodeWithText(warning, substring = true).performScrollTo().assertIsDisplayed()
        val fields = onAllNodes(hasSetTextAction())
        fields[0].performTextReplacement("Kim")
        fields[1].performTextReplacement("@kim:example.org")
        onNodeWithText("Einladung prüfen").assertIsNotEnabled()
        val warningInDialog = onNode(hasText(warning, substring = true) and hasAnyAncestor(isDialog()))
        onAllNodes(isSelectable())[0].performScrollTo().performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        warningInDialog.assertDoesNotExist()
        onNode(hasText("Zurück") and hasAnyAncestor(isDialog())).performClick()
        onAllNodes(isSelectable())[1].performScrollTo().performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        warningInDialog.performScrollTo().assertIsDisplayed()
        onNode(hasText(id) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        runOnIdle { assertThat(form.answer.isCompleted).isFalse() }
        onNodeWithText("Bestätigen").performClick()
        runOnIdle { assertThat(form.answer.getCompleted()?.role).isSameInstanceAs(role) }
    }

    @Test
    fun personalInvitationDisplaysVerifiedNameAndOneReferenceOnBothScreens() = runAndroidComposeUiTest<ComponentActivity> {
        val id = "personal-" + "c".repeat(32)
        val role = MemberRole(id, id, listOf("operator.read"))
        val other = role.copy(name = "member", agent = "main")
        val receipt = AgentReceipt(AgentProposal("Mira", id), AgentReceipt.State.Configured)
        val form = MemberForm("default", listOf(other, role), receipt)
        assertThat(form.roles.single()).isSameInstanceAs(role)
        assertThat(runCatching { MemberForm("default", listOf(other), receipt) }.isFailure).isTrue()
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form) }
            }
        }
        onNodeWithText("Mira").performScrollTo().assertIsDisplayed()
        onAllNodesWithText(id).assertCountEquals(1)
        onNodeWithText("main").assertDoesNotExist()
        val fields = onAllNodes(hasSetTextAction())
        fields[0].performTextReplacement("Kim")
        fields[1].performTextReplacement("@kim:example.org")
        onNodeWithText("Einladung prüfen").assertIsNotEnabled()
        onNode(isSelectable()).performScrollTo().performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        for (value in listOf("Mira", id, "Agenten-ID und Rolle", "Lesezugriff (erforderlich)")) {
            onNode(hasText(value) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        onNodeWithText("Bestätigen").performClick()
        runOnIdle { assertThat(form.answer.isCompleted).isTrue() }
    }

    @Test
    fun selectedMemberIsFixedAndTheInvitationStillRequiresConfirmation() = runAndroidComposeUiTest<ComponentActivity> {
        val role = MemberRole("member", "main", listOf("operator.read"), ExistingMember("second", "Test Person", "review"))
        val form = MemberForm("default", listOf(role), selectedMember = role)
        assertThat(runCatching { MemberForm("default", listOf(role), selectedMember = role.copy()) }.isFailure).isTrue()
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form) }
            }
        }
        onAllNodes(isSelectable()).assertCountEquals(0)
        onNodeWithText("Einladung prüfen").assertIsNotEnabled()
        onNode(hasSetTextAction()).performTextReplacement("@person:example.org")
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        for (value in listOf("Test Person", "second", "member", "main", "@person:example.org")) {
            onNode(hasText(value) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        onNode(hasText("Zurück") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(form.answer.isCompleted).isFalse() }
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Bestätigen").performClick()
        runOnIdle { assertThat(form.answer.isCompleted).isTrue() }
    }

    @Test
    fun newPersonRequiresAnExplicitRoleAndFinalConfirmation() = runAndroidComposeUiTest<ComponentActivity> {
        val role = MemberRole("member", "main", listOf("operator.read"))
        val form = MemberForm("default", listOf(role))
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form) }
            }
        }
        val fields = onAllNodes(hasSetTextAction())
        fields[0].performTextReplacement("New member")
        fields[1].performTextReplacement("@person:example.org")
        onNodeWithText("Einladung prüfen").assertIsNotEnabled()
        onNode(isSelectable()).performScrollTo().performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        for (value in listOf("New member", "@person:example.org", "default", "member", "main", "Lesezugriff (erforderlich)")) {
            onNode(hasText(value) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        runOnIdle { assertThat(form.answer.isCompleted).isFalse() }
        onNodeWithText("Bestätigen").performClick()
        runOnIdle { assertThat(form.answer.isCompleted).isTrue() }
    }

    @Test
    fun existingPersonHasNoEditableNameAndReviewShowsTheChosenProfile() = runAndroidComposeUiTest<ComponentActivity> {
        val roles = listOf("first", "second").map { id ->
            MemberRole("member", "main", listOf("operator.read"), ExistingMember(id, "Test Person", id))
        }
        val form = MemberForm("default", roles)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form) }
            }
        }
        onNode(hasSetTextAction()).performTextReplacement("@person:example.org")
        onNodeWithText("Einladung prüfen").assertIsNotEnabled()
        onNode(hasText("dieselbe Matrix-ID", substring = true)).performScrollTo().assertIsDisplayed()
        onAllNodes(isSelectable())[1].performScrollTo().performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        for (value in listOf("Test Person", "second", "member", "main", "@person:example.org")) {
            onNode(hasText(value) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        }
        onNode(hasText("Zurück") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(form.answer.isCompleted).isFalse() }
    }

    @Test
    fun replacementRequiresAnExplicitDecisionForTheDisplayedKeys() = runAndroidComposeUiTest<ComponentActivity> {
        val sent = mutableListOf<KeyChange>()
        val pending = androidx.compose.runtime.mutableStateOf<String?>(null)
        val active = "b".repeat(64)
        val first = "c".repeat(64)
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ManagementRecovery("a".repeat(64), active, pending.value) { sent.add(it) }
                }
            }
        }
        onAllNodesWithText("Ersatz prüfen und verwenden").assertCountEquals(0)
        onNodeWithText("Ersatzschlüssel vorbereiten").performClick()
        onNode(hasText("Bestätigen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { pending.value = first }
        onNodeWithText("Ersatz prüfen und verwenden").performScrollTo().performClick()
        onNode(hasText(active) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        onNode(hasText(first) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        runOnIdle { pending.value = "d".repeat(64) }
        onAllNodes(isDialog()).assertCountEquals(0)
        onNodeWithText("Ersatz verwerfen").performScrollTo().performClick()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(sent).containsExactly(KeyChange.Prepare) }
        onNodeWithText("Ersatz prüfen und verwenden").performScrollTo().performClick()
        onNode(hasText("Bestätigen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(sent).containsExactly(KeyChange.Prepare, KeyChange.Activate).inOrder() }
    }

    @Test
    fun twoInvitationsNeedAnExplicitSelectionAndConfirmation() = runAndroidComposeUiTest<ComponentActivity> {
        val offers = listOf(EnrollmentRow.RoomOffer("one", "!a:test"), EnrollmentRow.RoomOffer("two", "!b:test"))
        val row = request.copy(applicant = null, roomChoices = offers, assignment = EnrollmentRow.Assignment("Guest", "main"))
        val sent = mutableListOf<EnrollmentDecision>()
        setContent {
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { ReviewRow(row, false) { sent.add(it) } }
            }
        }
        onNodeWithText("Chat-Einladung annehmen").assertDoesNotExist()
        onNodeWithText("!a:test").performScrollTo().performClick()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(sent).isEmpty() }
        onNodeWithText("!b:test").performScrollTo().performClick()
        onNode(hasText("!b:test", substring = true) and hasAnyAncestor(isDialog())).assertExists()
        onNode(hasText("Bestätigen") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertThat(sent).containsExactly(EnrollmentDecision.ChooseRoom(offers.last())) }
    }

    @Test
    fun compareShowsTheMatrixDeviceOnlyForTheRightRowAndNeverCommits() = runAndroidComposeUiTest<ComponentActivity> {
        val first = EnrolledOperator("one", "member", "Example", "e".repeat(64), "reader", "main", listOf("operator.read"), true)
        val second = EnrolledOperator("two", "member", "Example", "f".repeat(64), "reader", "main", listOf("operator.read"), true)
        val review = DeviceReview(listOf(first, second))
        setContent {
            androidx.compose.runtime.LaunchedEffect(review) {
                review.awaitDecision { row -> if (row === second) VerifiedMatrixDevice("@alex:example.org", "DEVICE-B") else null }
            }
            ElementTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { PersonalDeviceFields(review) }
            }
        }
        onAllNodes(hasText("Matrix-Gerät prüfen"))[1].performScrollTo().performClick()
        onNodeWithText("DEVICE-B").performScrollTo().assertIsDisplayed()
        runOnIdle { assertThat(review.choice.isCompleted).isFalse() }
        onAllNodes(hasText("Zugang entziehen"))[0].performScrollTo().performClick()
        onNode(hasText("DEVICE-B") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        onAllNodes(hasText("Zugang entziehen"))[1].performScrollTo().performClick()
        onNode(hasText("@alex:example.org") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        onNode(hasText("DEVICE-B") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        onNode(hasText("Abbrechen") and hasAnyAncestor(isDialog())).performClick()
        onAllNodes(hasText("Matrix-Gerät prüfen"))[0].performScrollTo().performClick()
        onNodeWithText("Kein Matrix-Gerät bestätigt", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("DEVICE-B").assertDoesNotExist()
        runOnIdle { assertThat(review.choice.isCompleted).isFalse() }
    }
}

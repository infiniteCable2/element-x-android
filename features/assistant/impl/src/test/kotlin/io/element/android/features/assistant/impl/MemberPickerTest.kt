/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.assistant.impl

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Config(qualifiers = "de-w360dp-h640dp")
class MemberPickerTest : RobolectricTest() {
    private val owner = SessionId("@owner:example.org")
    private val person = "@ava:example.org"
    private val role = MemberRole("member", "main", listOf("operator.read"))
    private val fixed = role.copy(existing = ExistingMember("two", "Ava", "review"))
    private fun existing() = MemberForm("default", listOf(fixed), selectedMember = fixed)
    private fun entry(id: String) = MatrixAccounts.Entry(id, locked = false, suspended = false, deactivated = false)

    private inner class Source : MatrixAccounts {
        override val enabled = true
        val changes = MutableStateFlow(0)
        val requests = mutableListOf<Int?>()
        var more = false
        var denied = false
        var next: CompletableDeferred<MatrixAccounts.Page?>? = null
        var rows = listOf(entry(owner.value), entry(person), entry("@foreign:elsewhere.org"), entry("@locked:example.org").copy(locked = true),
            entry("@suspended:example.org").copy(suspended = true), entry("@gone:example.org").copy(deactivated = true))
        override fun changes(account: SessionId) = changes.map { Unit }
        override suspend fun read(account: SessionId, offset: Int?): MatrixAccounts.Page? {
            assertThat(account).isEqualTo(owner)
            requests.add(offset)
            if (denied) return null
            next?.let { return it.await() }
            val candidates = when {
                offset == null -> emptyList()
                more && offset == 0 -> rows.filter { it.locked }
                else -> rows
            }
            return MatrixAccounts.Page(SystemClock.elapsedRealtime() + 45000, candidates, more && offset == 0)
        }
    }

    @Test
    fun withoutMatrixPermissionTheFormNeverLoadsAList() = runAndroidComposeUiTest<ComponentActivity> {
        val source = Source().apply { denied = true }
        val form = existing()
        setContent { ElementTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form, MemberDirectory(owner, source)) } } }
        onNodeWithText("Matrix-Konto auswählen").assertDoesNotExist()
        onNode(hasSetTextAction()).performTextReplacement(person)
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Bestätigen").performClick()
        runOnIdle {
            assertThat(source.requests).containsExactly(null as Int?)
            assertThat(form.answer.getCompleted()?.sender).isEqualTo(person)
        }
    }

    @Test
    fun onlyAConfirmedSelectionAndFreshPageCompleteAnExistingInvitation() = runAndroidComposeUiTest<ComponentActivity> {
        val form = existing()
        val source = Source()
        source.more = true
        setContent { ElementTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form, MemberDirectory(owner, source)) } } }
        onNodeWithText("Matrix-Konto auswählen").performScrollTo().performClick()
        onNodeWithText("Weiter").performClick()
        for (blocked in source.rows.filter { it.id != person }) onNodeWithText(blocked.id).assertDoesNotExist()
        onNodeWithText(person).performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        runOnIdle {
            assertThat(source.requests).containsExactly(null, 0, 40).inOrder()
            assertThat(form.answer.isCompleted).isFalse()
        }
        onNodeWithText("Bestätigen").performClick()
        runOnIdle {
            assertThat(source.requests).containsExactly(null, 0, 40, 40).inOrder()
            val draft = checkNotNull(form.answer.getCompleted())
            assertThat(draft.sender).isEqualTo(person)
            assertThat(draft.role).isSameInstanceAs(fixed)
        }
    }

    @Test
    fun disabledAccountAtConfirmationCancelsNewInvitationAndKeepsName() = runAndroidComposeUiTest<ComponentActivity> {
        val form = MemberForm("default", listOf(role))
        val source = Source()
        setContent { ElementTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form, MemberDirectory(owner, source)) } } }
        onAllNodes(hasSetTextAction())[0].performTextReplacement("Ava")
        onNodeWithText("Matrix-Konto auswählen").performScrollTo().performClick()
        onNodeWithText(person).performClick()
        onNodeWithText("Einladung prüfen").assertIsNotEnabled()
        onNode(isSelectable()).performScrollTo().performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        runOnIdle { source.rows = listOf(entry(person).copy(suspended = true), entry("@other:example.org")) }
        onNodeWithText("Bestätigen").performClick()
        onNodeWithText("Konto nicht mehr bestätigt", substring = true).assertExists()
        onNodeWithText(person).assertDoesNotExist()
        onNodeWithText("Ava").assertExists()
        onNodeWithText("Einladung prüfen").assertIsNotEnabled()
        runOnIdle { assertThat(form.answer.isCompleted).isFalse() }
    }

    @Test
    fun lostMatrixGrantClearsAnOpenReviewWithoutDisablingManualInvitations() = runAndroidComposeUiTest<ComponentActivity> {
        val form = existing()
        val source = Source()
        setContent { ElementTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form, MemberDirectory(owner, source)) } } }
        onNodeWithText("Matrix-Konto auswählen").performScrollTo().performClick()
        onNodeWithText(person).performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        runOnIdle {
            source.denied = true
            source.changes.value++
        }
        onNodeWithText("Bestätigen").assertDoesNotExist()
        onNodeWithText("Matrix-Konto auswählen").assertDoesNotExist()
        onNodeWithText(person).assertDoesNotExist()
        onNode(hasSetTextAction()).performTextReplacement("@different:example.org")
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Bestätigen").performClick()
        runOnIdle { assertThat(form.answer.getCompleted()?.sender).isEqualTo("@different:example.org") }
    }

    @Test
    fun serverWithdrawalWhileConfirmingDiscardsLateReplyAndRestorationNeedsAnotherChoice() = runAndroidComposeUiTest<ComponentActivity> {
        val form = existing()
        val source = Source()
        val pending = CompletableDeferred<MatrixAccounts.Page?>()
        setContent { ElementTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form, MemberDirectory(owner, source)) } } }
        onNodeWithText("Matrix-Konto auswählen").performScrollTo().performClick()
        onNodeWithText(person).performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        runOnIdle { source.next = pending }
        onNodeWithText("Bestätigen").performClick()
        runOnIdle {
            assertThat(source.requests).containsExactly(null, 0, 0).inOrder()
            // The grant is withdrawn on the server. No local session change is emitted.
            source.denied = true
        }
        mainClock.advanceTimeBy(31_000)
        onNodeWithText("Bestätigen").assertDoesNotExist()
        onNodeWithText(person).assertDoesNotExist()
        onNodeWithText("Matrix-Konto auswählen").assertDoesNotExist()
        onNodeWithText("Einladung prüfen").assertIsNotEnabled()
        runOnIdle {
            assertThat(source.requests).containsExactly(null, 0, 0, 0, null).inOrder()
            source.next = null
            source.denied = false
            source.changes.value++
        }
        onNodeWithText("Matrix-Konto auswählen").assertExists()
        runOnIdle { pending.complete(MatrixAccounts.Page(SystemClock.elapsedRealtime() + 45000, source.rows, false)) }
        onNodeWithText(person).assertDoesNotExist()
        onNodeWithText("Bestätigen").assertDoesNotExist()
        onNodeWithText("Einladung prüfen").assertIsNotEnabled()
        runOnIdle { assertThat(form.answer.isCompleted).isFalse() }
        val other = "@second:example.org"
        runOnIdle { source.rows = listOf(entry(other)) }
        onNodeWithText("Matrix-Konto auswählen").performScrollTo().performClick()
        onNodeWithText(other).performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        runOnIdle { assertThat(form.answer.isCompleted).isFalse() }
        onNodeWithText("Bestätigen").performClick()
        runOnIdle { assertThat(form.answer.getCompleted()?.sender).isEqualTo(other) }
    }

    @Test
    fun closingReviewCancelsLateConfirmationAndNeverSubmits() = runAndroidComposeUiTest<ComponentActivity> {
        val source = Source()
        val form = existing()
        val pending = CompletableDeferred<MatrixAccounts.Page?>()
        val show = mutableStateOf(true)
        setContent {
            if (show.value) ElementTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MemberFields(form, MemberDirectory(owner, source)) } }
        }
        runOnIdle { assertThat(source.requests).containsExactly(null as Int?) }
        onNodeWithText("Matrix-Konto auswählen").performScrollTo().performClick()
        onNodeWithText(person).performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        runOnIdle { source.next = pending }
        onNodeWithText("Bestätigen").performClick()
        runOnIdle {
            assertThat(source.requests).containsExactly(null, 0, 0).inOrder()
            show.value = false
        }
        runOnIdle { pending.complete(MatrixAccounts.Page(SystemClock.elapsedRealtime() + 45000, source.rows, false)) }
        runOnIdle { assertThat(form.answer.isCompleted).isFalse() }
    }
}

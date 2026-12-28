/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MatrixRegistrationTest : RobolectricTest() {
    private val user = "@helper:example.org"
    private val device = "TABLET"

    @Test
    fun acceptsOnlyTheCurrentBindingAndNoRights() {
        val body = """{"user":"$user","device":"$device","login_id":42}"""
        assertThat(decodeMatrixBinding(body, user, device)).isEqualTo(MatrixBinding(user, device, 42))
        for (invalid in listOf(
            body.replace(user, "@other:example.org"),
            body.replace(device, "OTHER"),
            body.replace("42", "-1"),
            body.replace("42", "0"),
            body.replace("42", "true"),
            body.replace("42", "\"42\""),
            body.dropLast(1) + ""","approval_mode":"device"}""",
        )) {
            assertThat(runCatching { decodeMatrixBinding(invalid, user, device) }.isFailure).isTrue()
        }
    }

    @Test
    fun revocationDiscardsTheReferenceAndKeyAction() = runAndroidComposeUiTest<ComponentActivity> {
        val current = MutableStateFlow<MatrixBinding?>(MatrixBinding(user, device, 42))
        val source = object : MatrixAccounts {
            override val enabled = true
            override fun changes(account: SessionId) = current.map { Unit }
            override suspend fun binding(account: SessionId) = current.value
            override suspend fun read(account: SessionId, offset: Int?) = error("No account access during setup")
        }
        var closed = false
        setContent { ElementTheme { MatrixRegistrationScreen(SessionId(user), source) { closed = true } } }
        onNodeWithText("42").assertExists()
        onNodeWithText("Prepare Matrix device key").assertExists()
        onNodeWithText("Unlock account list").assertDoesNotExist()
        runOnIdle { current.value = null }
        onNodeWithText("42").assertDoesNotExist()
        onNodeWithText("Prepare Matrix device key").assertDoesNotExist()
        runOnIdle { assertThat(closed).isTrue() }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ManagementSessionBoundaryTest : RobolectricTest() {
    @Test
    fun invalidationClearsLoadedDetailsAndCancelsRunningWorkWithoutReopening() = runAndroidComposeUiTest<ComponentActivity> {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var closed = 0
        var cancelled = false
        setContent {
            ManagementSessionBoundary(changes, { closed++ }) {
                BasicText("Details")
                LaunchedEffect(Unit) {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled = true
                    }
                }
            }
        }
        onNodeWithText("Details").assertDoesNotExist()
        runOnIdle { check(changes.tryEmit(Unit)) }
        onNodeWithText("Details").assertIsDisplayed()
        runOnIdle { check(changes.tryEmit(Unit)) }
        onNodeWithText("Details").assertDoesNotExist()
        runOnIdle {
            assertThat(cancelled).isTrue()
            assertThat(closed).isEqualTo(1)
            check(changes.tryEmit(Unit))
        }
        onNodeWithText("Details").assertDoesNotExist()
    }

    @Test
    fun accountChangeDisposesPreviousContentBeforeNewSignal() = runAndroidComposeUiTest<ComponentActivity> {
        val first = MutableSharedFlow<Unit>(replay = 1).apply { check(tryEmit(Unit)) }
        val second = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val current = mutableStateOf(first)
        var closed = false
        setContent {
            ManagementSessionBoundary(current.value, { closed = true }) { BasicText("Directory") }
        }
        onNodeWithText("Directory").assertIsDisplayed()
        runOnIdle { current.value = second }
        onNodeWithText("Directory").assertDoesNotExist()
        runOnIdle {
            assertThat(closed).isFalse()
            check(second.tryEmit(Unit))
        }
        onNodeWithText("Directory").assertIsDisplayed()
    }

    @Test
    fun missingSessionCannotOpenDetails() = runAndroidComposeUiTest<ComponentActivity> {
        var closed = false
        setContent {
            ManagementSessionBoundary(emptyFlow(), { closed = true }) { BasicText("Directory") }
        }
        onNodeWithText("Directory").assertDoesNotExist()
        runOnIdle { assertThat(closed).isTrue() }
    }

    @Test
    fun observationEndingAfterInitialSignalRemovesLoadedData() = runAndroidComposeUiTest<ComponentActivity> {
        val end = CompletableDeferred<Unit>()
        val changes = flow {
            emit(Unit)
            end.await()
        }
        var closed = false
        setContent {
            ManagementSessionBoundary(changes, { closed = true }) { BasicText("Status") }
        }
        onNodeWithText("Status").assertIsDisplayed()
        runOnIdle { end.complete(Unit) }
        onNodeWithText("Status").assertDoesNotExist()
        runOnIdle { assertThat(closed).isTrue() }
    }

    @Test
    fun observationFailureClosesThePage() = runAndroidComposeUiTest<ComponentActivity> {
        val changes = flow<Unit> { error("Unavailable") }
        var closed = false
        setContent {
            ManagementSessionBoundary(changes, { closed = true }) { BasicText("Directory") }
        }
        onNodeWithText("Directory").assertDoesNotExist()
        runOnIdle { assertThat(closed).isTrue() }
    }
}

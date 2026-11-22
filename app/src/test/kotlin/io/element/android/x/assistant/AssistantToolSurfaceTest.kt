/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolLauncherFactory
import io.element.android.features.androidtoolbox.api.ChargerStopConfirmation
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Test

class AssistantToolSurfaceTest {
    private val factory = AndroidToolLauncherFactory { visible ->
        mockk<AndroidToolLauncher> { every { isInteractive() } answers { visible() } }
    }

    @Test
    fun `no surface hidden windows and unbound windows cannot launch`() {
        val surface = AssistantToolSurface(factory)
        val owner = Any()
        var visible = false
        assertThat(surface.launcher.isInteractive()).isFalse()
        surface.bind(owner) { visible }
        assertThat(surface.launcher.isInteractive()).isFalse()
        visible = true
        assertThat(surface.launcher.isInteractive()).isTrue()
        visible = false
        assertThat(surface.launcher.isInteractive()).isFalse()
        visible = true
        surface.unbind(owner)
        assertThat(surface.launcher.isInteractive()).isFalse()
    }

    @Test
    fun `invocation lease is independent of window visibility and other invocations`() {
        val surface = AssistantToolSurface(factory)
        var granted = true
        val scoped = surface.forInvocation { granted }
        assertThat(scoped.isInteractive()).isFalse()
        surface.bind(Any()) { true }
        assertThat(scoped.isInteractive()).isTrue()
        granted = false
        assertThat(scoped.isInteractive()).isFalse()
        assertThat(surface.launcher.isInteractive()).isTrue()
    }

    @Test
    fun `destroying an old session cannot revoke the replacement window`() {
        val surface = AssistantToolSurface(factory)
        val oldOwner = Any()
        val newOwner = Any()
        surface.bind(oldOwner) { true }
        surface.bind(newOwner) { true }
        surface.unbind(oldOwner)
        assertThat(surface.launcher.isInteractive()).isTrue()
        surface.unbind(newOwner)
        assertThat(surface.launcher.isInteractive()).isFalse()
    }

    @Test
    fun `stop consent is tied to one prompt and the exact window lease`() = runTest {
        val surface = AssistantToolSurface(factory)
        val owner = Any()
        val invocation = surface.forInvocation { true }
        surface.bind(owner) { true }
        val first = async(start = CoroutineStart.UNDISPATCHED) { invocation.confirmChargerStop("000123") }
        val stale = checkNotNull(surface.chargerStop.value)
        surface.answerChargerStop(stale, approved = false)
        assertThat(first.await()).isEqualTo(ChargerStopConfirmation.Declined)

        val second = async(start = CoroutineStart.UNDISPATCHED) { invocation.confirmChargerStop("000124") }
        val current = checkNotNull(surface.chargerStop.value)
        assertThat(current.deviceKey).isEqualTo("000124")
        surface.answerChargerStop(stale, approved = true)
        assertThat(second.isCompleted).isFalse()
        surface.answerChargerStop(current, approved = true)
        val answer = second.await() as ChargerStopConfirmation.Approved
        assertThat(answer.isCurrent()).isTrue()
        surface.bind(Any()) { true }
        assertThat(answer.isCurrent()).isFalse()
    }

    @Test
    fun `hidden or locked surfaces cannot confirm a charging stop`() = runTest {
        val surface = AssistantToolSurface(factory)
        val owner = Any()
        surface.bind(owner) { true }
        assertThat(surface.forInvocation(lockscreenNavigationOnly = true) { true }.confirmChargerStop("000123"))
            .isEqualTo(ChargerStopConfirmation.Unavailable)
        val confirm = async(start = CoroutineStart.UNDISPATCHED) { surface.forInvocation { true }.confirmChargerStop("000123") }
        surface.unbind(owner)
        assertThat(confirm.await()).isEqualTo(ChargerStopConfirmation.Expired)
        assertThat(surface.chargerStop.value).isNull()
    }
}

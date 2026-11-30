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
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class AssistantToolSurfaceTest {
    private val appForeground = MutableStateFlow(false)
    private val notification = mockk<ChargerStopNotification>(relaxed = true)
    private val factory = AndroidToolLauncherFactory { visible ->
        mockk<AndroidToolLauncher> { every { isInteractive() } answers { visible() } }
    }

    private fun surface() = AssistantToolSurface(factory, mockk { every { isInForeground } returns appForeground }, notification)

    @Test
    fun `no surface hidden windows and unbound windows cannot launch`() {
        val surface = surface()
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
        val surface = surface()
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
        val surface = surface()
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
        val surface = surface()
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
        val surface = surface()
        val owner = Any()
        surface.bind(owner) { true }
        assertThat(surface.forInvocation(lockscreenNavigationOnly = true) { true }.confirmChargerStop("000123"))
            .isEqualTo(ChargerStopConfirmation.Unavailable)
        val confirm = async(start = CoroutineStart.UNDISPATCHED) { surface.forInvocation { true }.confirmChargerStop("000123") }
        surface.unbind(owner)
        assertThat(confirm.await()).isEqualTo(ChargerStopConfirmation.Expired)
        assertThat(surface.chargerStop.value).isNull()
    }

    @Test
    fun `profile calls keep consent tied to an active visible assistant window`() = runTest {
        val surface = surface()
        var authorised = true
        var activeCall = false
        val profile = surface.forProfileInvocation({ authorised }) { activeCall }
        assertThat(profile.permitsBackgroundActions).isTrue()
        assertThat(surface.forInvocation { true }.permitsBackgroundActions).isFalse()
        surface.bind(Any()) { true }
        assertThat(profile.isInteractive()).isFalse()
        appForeground.value = true
        assertThat(profile.isInteractive()).isTrue()
        assertThat(profile.confirmChargerStop("000123")).isEqualTo(ChargerStopConfirmation.Unavailable)
        appForeground.value = false
        activeCall = true
        assertThat(profile.isInteractive()).isTrue()
        assertThat(profile.requiresBackgroundLocationPermission).isTrue()
        authorised = false
        assertThat(profile.isInteractive()).isFalse()
    }

    @Test
    fun `standalone prompt requires the current unlocked window and retains it until the action finishes`() = runTest {
        every { notification.show(any()) } returns true
        val surface = surface()
        var authorized = true
        var visible = false
        val launcher = surface.forProfileInvocation({ authorized }) { false }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { launcher.confirmChargerStop("000123") }
        val pending = checkNotNull(surface.chargerStop.value)
        val token = checkNotNull(pending.notificationToken)
        verify(exactly = 1) { notification.show(token) }
        surface.bind(Any()) { true }
        surface.answerChargerStop(pending, approved = true)
        assertThat(waiting.isCompleted).isFalse()
        visible = true
        surface.answerNotifiedChargerStop(pending, approved = true) { visible }
        val approval = waiting.await() as ChargerStopConfirmation.Approved
        assertThat(approval.isCurrent()).isTrue()
        authorized = false
        assertThat(approval.isCurrent()).isFalse()
        authorized = true
        approval.release()
        assertThat(approval.isCurrent()).isFalse()
        assertThat(surface.chargerStop.value).isNull()
        verify(exactly = 1) { notification.cancel(token) }
    }

    @Test
    fun `standalone prompt expires on a hidden window and stale answers cannot approve a new request`() = runTest {
        every { notification.show(any()) } returns true
        val surface = surface()
        val launcher = surface.forProfileInvocation({ true }) { false }
        val first = async(start = CoroutineStart.UNDISPATCHED) { launcher.confirmChargerStop("000123") }
        val expired = checkNotNull(surface.chargerStop.value)
        surface.answerNotifiedChargerStop(expired, approved = true) { false }
        assertThat(first.await()).isEqualTo(ChargerStopConfirmation.Expired)
        val second = async(start = CoroutineStart.UNDISPATCHED) { launcher.confirmChargerStop("000123") }
        val pending = checkNotNull(surface.chargerStop.value)
        assertThat(pending.notificationToken).isNotEqualTo(expired.notificationToken)
        surface.answerNotifiedChargerStop(expired, approved = true) { true }
        assertThat(second.isCompleted).isFalse()
        surface.expireNotifiedChargerStop(pending)
        assertThat(second.await()).isEqualTo(ChargerStopConfirmation.Expired)
        assertThat(surface.chargerStop.value).isNull()
    }
}

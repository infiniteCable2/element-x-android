/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolLauncherFactory
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.ChargerStopConfirmation
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Test

class AssistantToolSurfaceTest {
    private val notification = mockk<ChargerStopNotification>(relaxed = true)
    private val factory = AndroidToolLauncherFactory { visible ->
        mockk<AndroidToolLauncher> { every { isInteractive() } answers { visible() } }
    }

    private fun surface() = AssistantToolSurface(factory, notification)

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
        val scoped = surface.forInvocation(remainingMs = { 27_000L }) { granted }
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
        val invocation = surface.forInvocation(remainingMs = { 27_000L }) { true }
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
        assertThat(surface.forInvocation(remainingMs = { 27_000L }) { false }.confirmChargerStop("000123"))
            .isEqualTo(ChargerStopConfirmation.Unavailable)
        val confirm = async(start = CoroutineStart.UNDISPATCHED) { surface.forInvocation(remainingMs = { 27_000L }) { true }.confirmChargerStop("000123") }
        surface.unbind(owner)
        assertThat(confirm.await()).isEqualTo(ChargerStopConfirmation.Expired)
        assertThat(surface.chargerStop.value).isNull()
    }

    @Test
    fun `profile calls keep consent tied to an active visible assistant window`() = runTest {
        val surface = surface()
        var authorised = true
        var activeCall = false
        val profile = surface.forInvocation(remainingMs = { 27_000L }, hasForegroundCall = { activeCall }) { authorised }
        assertThat(profile.permitsBackgroundActions).isTrue()
        assertThat(surface.forInvocation(remainingMs = { 27_000L }) { true }.permitsBackgroundActions).isTrue()
        surface.bind(Any()) { true }
        assertThat(profile.isInteractive()).isFalse()
        val elementWindow = Any()
        surface.bindElementWindow(elementWindow) { true }
        assertThat(profile.isInteractive()).isTrue()
        surface.unbindElementWindow(elementWindow)
        assertThat(profile.isInteractive()).isFalse()
        assertThat(profile.confirmChargerStop("000123")).isEqualTo(ChargerStopConfirmation.Unavailable)
        activeCall = true
        assertThat(profile.isInteractive()).isTrue()
        assertThat(profile.requiresBackgroundLocationPermission).isFalse()
        authorised = false
        assertThat(profile.isInteractive()).isFalse()
    }

    @Test
    fun `standalone prompt requires the current unlocked window and retains it until the action finishes`() = runTest {
        every { notification.show(any()) } returns true
        val surface = surface()
        var authorized = true
        var visible = false
        val launcher = surface.forInvocation(remainingMs = { 27_000L }, hasForegroundCall = { false }) { authorized }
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
        val launcher = surface.forInvocation(remainingMs = { 27_000L }, hasForegroundCall = { false }) { true }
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

    @Test
    fun `a remote app handoff reaches Android once without a local call or window`() = runTest {
        val platform = mockk<AndroidToolLauncher>()
        val launchers = object : AndroidToolLauncherFactory by factory {
            override fun createForAppHandoff(isAuthorised: () -> Boolean) = platform
        }
        val surface = AssistantToolSurface(launchers, notification)
        val node = surface.forInvocation(remainingMs = { 27_000L }, hasForegroundCall = { false }) { true }
        val submitted = AndroidToolResult.Success(JsonObject(emptyMap()))
        var attempts = 0
        assertThat(node.handoffToApp("Open map") { launcher ->
            assertThat(launcher).isSameInstanceAs(platform)
            attempts++
            submitted
        }).isSameInstanceAs(submitted)
        assertThat(attempts).isEqualTo(1)
        verify(exactly = 0) { notification.showAppHandoff(any(), any()) }
    }

    @Test
    fun `an explicit platform refusal offers one user initiated handoff`() = runTest {
        every { notification.showAppHandoff(any(), any()) } returns true
        val platform = mockk<AndroidToolLauncher>()
        val launchers = object : AndroidToolLauncherFactory by factory {
            override fun createForAppHandoff(isAuthorised: () -> Boolean) = platform
        }
        val surface = AssistantToolSurface(launchers, notification)
        val node = surface.forInvocation(remainingMs = { 27_000L }, hasForegroundCall = { false }) { true }
        val submitted = AndroidToolResult.Success(JsonObject(emptyMap()))
        var attempts = 0
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            node.handoffToApp("Open map") { launcher ->
                attempts++
                if (launcher === platform) AndroidToolResult.Failure(AndroidToolResult.Reason.ACTIVITY_START_DENIED, "Blocked") else submitted
            }
        }
        val prompt = checkNotNull(surface.androidHandoff.value)
        assertThat(attempts).isEqualTo(1)
        surface.answerAndroidHandoff(prompt, approved = true) { true }
        assertThat(result.await()).isSameInstanceAs(submitted)
        assertThat(attempts).isEqualTo(2)
    }

    @Test
    fun `profile handoff uses the confirmed phone window without an assistant call`() = runTest {
        every { notification.showAppHandoff(any(), any()) } returns true
        val surface = surface()
        val profile = surface.forInvocation(remainingMs = { 27_000L }, hasForegroundCall = { false }) { true }
        val response = AndroidToolResult.Success(JsonObject(emptyMap()))
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            profile.handoffToApp("Route preview") { local ->
                assertThat(local.isInteractive()).isTrue()
                response
            }
        }
        val pending = checkNotNull(surface.androidHandoff.value)
        assertThat(profile.isInteractive()).isFalse()
        verify(exactly = 1) { notification.showAppHandoff(pending.token, 27_000L) }
        surface.answerAndroidHandoff(pending, approved = true) { true }
        assertThat(waiting.await()).isSameInstanceAs(response)
        assertThat(surface.androidHandoff.value).isNull()
        verify(exactly = 1) { notification.cancel(pending.token) }
    }

    @Test
    fun `revocation while awaiting local approval prevents handoff and clears its notification`() = runTest {
        every { notification.showAppHandoff(any(), any()) } returns true
        val surface = surface()
        var authorised = true
        val profile = surface.forInvocation(remainingMs = { 27_000L }, hasForegroundCall = { false }) { authorised }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            profile.handoffToApp("Route preview") { error("A revoked action must never run") }
        }
        val pending = checkNotNull(surface.androidHandoff.value)
        authorised = false
        surface.answerAndroidHandoff(pending, approved = true) { true }
        assertThat((waiting.await() as AndroidToolResult.Failure).reason).isEqualTo(AndroidToolResult.Reason.DEVICE_INACTIVE)
        assertThat(surface.androidHandoff.value).isNull()
        verify(exactly = 1) { notification.cancel(pending.token) }
    }

    @Test
    fun `an expired approval token cannot confirm a later handoff`() = runTest {
        every { notification.showAppHandoff(any(), any()) } returns true
        val surface = surface()
        val profile = surface.forInvocation(remainingMs = { 27_000L }, hasForegroundCall = { false }) { true }
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            profile.handoffToApp("Route preview") { error("An expired action must never run") }
        }
        val expired = checkNotNull(surface.androidHandoff.value)
        assertThat((first.await() as AndroidToolResult.Failure).message).contains("expired")
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            profile.handoffToApp("Route preview") { error("A declined action must never run") }
        }
        val pending = checkNotNull(surface.androidHandoff.value)
        assertThat(pending.token).isNotEqualTo(expired.token)
        surface.answerAndroidHandoff(expired, approved = true) { true }
        assertThat(second.isCompleted).isFalse()
        surface.answerAndroidHandoff(pending, approved = false) { true }
        assertThat((second.await() as AndroidToolResult.Failure).reason).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        verify(exactly = 1) { notification.cancel(expired.token) }
        verify(exactly = 1) { notification.cancel(pending.token) }
    }
}

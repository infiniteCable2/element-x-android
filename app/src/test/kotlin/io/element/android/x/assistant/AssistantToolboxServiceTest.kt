/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Looper
import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.OpenClawNodeBinding
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.di.DependencyInjectionGraphOwner
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.services.appnavstate.api.AppForegroundStateService
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.x.di.AppBindings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(sdk = [33, 36], application = AssistantToolboxServiceTest.TestApplication::class)
class AssistantToolboxServiceTest : RobolectricTest() {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `saved Node switch starts the service once paired in the unlocked foreground`() = runTest {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val visible = MutableStateFlow(false)
        val foreground = mockk<AppForegroundStateService>(relaxUnitFun = true) {
            every { isInForeground } returns visible
        }
        val lock = MutableStateFlow<LockScreenLockState>(LockScreenLockState.Locked)
        val lockScreen = mockk<LockScreenService>(relaxUnitFun = true) {
            every { lockState } returns lock
            every { isSetupRequired() } returns MutableStateFlow(false)
        }
        AssistantNodeServiceStartup(app, backgroundScope, app.preferences, foreground, lockScreen, app.coordinator).startObserving()
        runCurrent()
        app.paired.value = OpenClawNodeBinding(app.chat.sessionId.value, app.chat.roomId.value, "@assistant:example.org", "PEER")
        runCurrent()
        assertThat(shadowOf(app).nextStartedService).isNull()

        app.selected.value = app.chat.copy(networkNodeEnabled = false)
        visible.value = true
        runCurrent()
        assertThat(shadowOf(app).nextStartedService).isNull()

        app.selected.value = app.chat
        runCurrent()
        assertThat(shadowOf(app).nextStartedService).isNull()

        lock.value = LockScreenLockState.Unlocked
        runCurrent()
        assertThat(shadowOf(app).nextStartedService).isNotNull()
    }

    @Test
    fun `a user started toolbox stays foreground and the notification stops its reader`() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        assertThat(AssistantToolboxService.start(app, app.chat.sessionId.value, app.chat.roomId.value)).isTrue()
        val start = checkNotNull(shadowOf(app).nextStartedService)
        val controller = Robolectric.buildService(AssistantToolboxService::class.java, start).create()
        val service = controller.get()
        try {
            assertThat(service.onStartCommand(start, 0, 1)).isEqualTo(Service.START_STICKY)
            shadowOf(Looper.getMainLooper()).idle()
            val notification = checkNotNull(shadowOf(service).lastForegroundNotification)
            assertThat(app.reading).isTrue()
            assertThat(notification.flags and Notification.FLAG_ONGOING_EVENT).isNotEqualTo(0)
            assertThat(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE).isNotEqualTo(0)
            assertThat(notification.category).isEqualTo(Notification.CATEGORY_SERVICE)
            val channel = service.getSystemService(NotificationManager::class.java).getNotificationChannel(notification.channelId)
            assertThat(channel.importance).isEqualTo(NotificationManager.IMPORTANCE_LOW)
            assertThat(channel.sound).isNull()
            assertThat(channel.canShowBadge()).isFalse()
            val expectedType = if (Build.VERSION.SDK_INT == 33) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            assertThat(service.foregroundServiceType).isEqualTo(expectedType)

            service.onStartCommand(start, 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.starts).isEqualTo(1)

            val stop = shadowOf(notification.actions.single().actionIntent).savedIntent
            assertThat(service.onStartCommand(stop, 0, 3)).isEqualTo(Service.START_REDELIVER_INTENT)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.reading).isFalse()
            assertThat(app.selected.value?.networkNodeEnabled).isFalse()
        } finally {
            controller.destroy()
        }
        assertThat(shadowOf(service).isLastForegroundNotificationAttached).isFalse()
    }

    @Test
    fun `system restart restores the enabled target and stops after the user revokes it`() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val controller = Robolectric.buildService(AssistantToolboxService::class.java).create()
        val service = controller.get()
        try {
            assertThat(service.onStartCommand(null, 0, 1)).isEqualTo(Service.START_STICKY)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.starts).isEqualTo(1)
            assertThat(app.reading).isTrue()

            app.selected.value = app.chat.copy(networkNodeEnabled = false)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.reading).isFalse()
        } finally {
            controller.destroy()
        }
        val restarted = Robolectric.buildService(AssistantToolboxService::class.java).create()
        try {
            restarted.get().onStartCommand(null, 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.starts).isEqualTo(1)
            assertThat(app.reading).isFalse()
            assertThat(shadowOf(restarted.get()).isStoppedBySelf).isTrue()
        } finally {
            restarted.destroy()
        }
    }

    @Test
    fun `user stop of a restored Node prevents the next system restoration`() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val controller = Robolectric.buildService(AssistantToolboxService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(null, 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            val stop = shadowOf(checkNotNull(shadowOf(service).lastForegroundNotification).actions.single().actionIntent).savedIntent
            assertThat(service.onStartCommand(stop, 0, 2)).isEqualTo(Service.START_REDELIVER_INTENT)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.selected.value?.networkNodeEnabled).isFalse()
            assertThat(app.reading).isFalse()
        } finally {
            controller.destroy()
        }
        val restarted = Robolectric.buildService(AssistantToolboxService::class.java).create()
        try {
            restarted.get().onStartCommand(null, 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.starts).isEqualTo(1)
            assertThat(shadowOf(restarted.get()).isStoppedBySelf).isTrue()
        } finally {
            restarted.destroy()
        }
    }

    @Test
    fun `a pending stop redelivered after process loss disables the Node without restoring it`() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val initial = Robolectric.buildService(AssistantToolboxService::class.java).create()
        val stop = try {
            initial.get().onStartCommand(null, 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            val notification = checkNotNull(shadowOf(initial.get()).lastForegroundNotification)
            shadowOf(notification.actions.single().actionIntent).savedIntent
        } finally {
            initial.destroy()
        }
        assertThat(app.selected.value?.networkNodeEnabled).isTrue()
        val restarted = Robolectric.buildService(AssistantToolboxService::class.java).create()
        try {
            restarted.get().onStartCommand(stop, Service.START_FLAG_REDELIVERY, 2)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.selected.value?.networkNodeEnabled).isFalse()
            assertThat(app.starts).isEqualTo(1)
            assertThat(app.reading).isFalse()
        } finally {
            restarted.destroy()
        }
    }

    @Test
    fun `enabling again during transport cleanup queues a fresh start for the same Node`() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        val cleanup = CompletableDeferred<Unit>()
        app.retirement = cleanup
        assertThat(AssistantToolboxService.start(app, app.chat.sessionId.value, app.chat.roomId.value)).isTrue()
        val start = checkNotNull(shadowOf(app).nextStartedService)
        val controller = Robolectric.buildService(AssistantToolboxService::class.java, start).create()
        val service = controller.get()
        try {
            service.onStartCommand(start, 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.starts).isEqualTo(1)

            app.selected.value = app.chat.copy(networkNodeEnabled = false)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.retiring).isTrue()
            app.selected.value = app.chat
            service.onStartCommand(start, 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.starts).isEqualTo(1)

            cleanup.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.starts).isEqualTo(2)
            assertThat(app.reading).isTrue()
        } finally {
            cleanup.complete(Unit)
            controller.destroy()
        }
    }

    @Test
    fun `changing or disabling the configured target revokes a running reader`() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        assertThat(AssistantToolboxService.start(app, app.chat.sessionId.value, app.chat.roomId.value)).isTrue()
        val start = checkNotNull(shadowOf(app).nextStartedService)
        val controller = Robolectric.buildService(AssistantToolboxService::class.java, start).create()
        val service = controller.get()
        try {
            service.onStartCommand(start, 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.reading).isTrue()
            val stop = shadowOf(checkNotNull(shadowOf(service).lastForegroundNotification).actions.single().actionIntent).savedIntent

            val other = app.chat.copy(roomId = RoomId("!other:example.org"))
            app.selected.value = other
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.reading).isFalse()
            service.onStartCommand(stop, 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.selected.value).isEqualTo(other)
        } finally {
            controller.destroy()
        }
    }

    class TestApplication : Application(), DependencyInjectionGraphOwner {
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!toolbox:example.org"), networkNodeEnabled = true)
        val selected = MutableStateFlow<AssistantChat?>(chat)
        val paired = MutableStateFlow<OpenClawNodeBinding?>(null)
        var reading = false
            private set
        var starts = 0
            private set
        var retirement: CompletableDeferred<Unit>? = null
        var retiring = false
            private set

        val preferences by lazy {
            mockk<AppPreferencesStore> {
                every { getAssistantChatFlow() } returns selected
                coEvery { setAssistantNetworkNodeEnabled(any(), any()) } coAnswers {
                    val target = firstArg<AssistantChat>()
                    selected.value = selected.value?.let {
                        if (it.hasSameTargetAs(target)) it.copy(networkNodeEnabled = secondArg()) else it
                    }
                }
            }
        }
        val coordinator by lazy {
            mockk<AssistantNodeCoordinator> {
                every { observeSavedBinding(chat.sessionId, chat.roomId) } returns paired
                coEvery { runStandalone(chat.sessionId.value, chat.roomId.value) } coAnswers {
                    reading = true
                    starts++
                    try {
                        awaitCancellation()
                    } finally {
                        retiring = true
                        withContext(NonCancellable) { retirement?.await() }
                        retiring = false
                        reading = false
                    }
                }
            }
        }
        override val graph: AppBindings by lazy {
            mockk {
                every { assistantNodeCoordinator() } returns coordinator
                every { preferencesStore() } returns preferences
            }
        }
    }
}

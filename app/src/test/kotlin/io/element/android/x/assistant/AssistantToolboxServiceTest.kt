/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.app.Application
import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Looper
import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.di.DependencyInjectionGraphOwner
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.x.di.AppBindings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(sdk = [33, 36], application = AssistantToolboxServiceTest.TestApplication::class)
class AssistantToolboxServiceTest : RobolectricTest() {
    @Test
    fun `a user started toolbox stays foreground and the notification stops its reader`() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        assertThat(AssistantToolboxService.start(app, app.chat)).isTrue()
        val start = checkNotNull(shadowOf(app).nextStartedService)
        val controller = Robolectric.buildService(AssistantToolboxService::class.java, start).create()
        val service = controller.get()
        try {
            assertThat(service.onStartCommand(start, 0, 1)).isEqualTo(Service.START_NOT_STICKY)
            shadowOf(Looper.getMainLooper()).idle()
            val notification = checkNotNull(shadowOf(service).lastForegroundNotification)
            assertThat(app.reading).isTrue()
            assertThat(notification.flags and Notification.FLAG_ONGOING_EVENT).isNotEqualTo(0)
            val expectedType = if (Build.VERSION.SDK_INT == 33) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            assertThat(service.foregroundServiceType).isEqualTo(expectedType)

            val stop = shadowOf(notification.actions.single().actionIntent).savedIntent
            service.onStartCommand(stop, 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(app.reading).isFalse()
        } finally {
            controller.destroy()
        }
        assertThat(shadowOf(service).isLastForegroundNotificationAttached).isFalse()
    }

    class TestApplication : Application(), DependencyInjectionGraphOwner {
        val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!toolbox:example.org"), voiceEnabled = true)
        var reading = false
            private set

        override val graph: AppBindings by lazy {
            val coordinator = mockk<AssistantNodeCoordinator> {
                coEvery { runStandalone(chat.sessionId.value, chat.roomId.value) } coAnswers {
                    reading = true
                    try {
                        awaitCancellation()
                    } finally {
                        reading = false
                    }
                }
            }
            mockk { every { assistantNodeCoordinator() } returns coordinator }
        }
    }
}

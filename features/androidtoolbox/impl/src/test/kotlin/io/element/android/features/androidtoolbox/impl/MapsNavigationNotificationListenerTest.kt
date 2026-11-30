/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.service.notification.StatusBarNotification
import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.libraries.di.DependencyInjectionGraphOwner
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = MapsNavigationNotificationListenerTest.TestApplication::class)
class MapsNavigationNotificationListenerTest : RobolectricTest() {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `disabling Maps forgets the route and stops reading notifications even with Android access`() = runTest {
        val manager = mockk<NotificationManager> {
            every { isNotificationListenerAccessGranted(any()) } returns true
        }
        val context = mockk<Context> {
            every { getSystemService(NotificationManager::class.java) } returns manager
            every { packageName } returns "example.element"
        }
        val status = MapsNavigationStatus(context, backgroundScope)
        val enabled = AssistantChat(
            sessionId = SessionId("@user:example.invalid"),
            roomId = RoomId("!room:example.invalid"),
            toolCapabilities = setOf(AndroidToolCapabilities.MAPS, AndroidToolCapabilities.MAPS_NAVIGATION_STATUS),
            mapsNavigationHistoryEnabled = true,
        )
        val chat = MutableStateFlow<AssistantChat?>(enabled)
        val preferences = mockk<AppPreferencesStore> {
            every { getAssistantChatFlow() } returns chat
        }
        val app = RuntimeEnvironment.getApplication() as TestApplication
        app.graph = object : MapsNavigationListenerBindings {
            override fun mapsNavigationStatus() = status
            override fun preferencesStore() = preferences
        }

        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val controller = Robolectric.buildService(MapsNavigationNotificationListener::class.java).create()
            try {
                val listener = controller.get()
                listener.onListenerConnected()
                runCurrent()
                listener.onNotificationPosted(navigationNotice("Turn left"))
                assertThat(status.snapshot().observation?.instruction).isEqualTo("Turn left")
                assertThat(status.navigationHistory.value.map { it.instruction }).containsExactly("Turn left")

                chat.value = enabled.copy(toolCapabilities = enabled.toolCapabilities + AndroidToolCapabilities.MAPS_DISABLED)
                runCurrent()
                val whileDisabled = navigationNotice("Turn right")
                listener.onNotificationPosted(whileDisabled)
                verify(exactly = 0) { whileDisabled.notification }
                assertThat(status.hasAndroidAccess()).isTrue()
                assertThat(status.snapshot().state).isEqualTo(MapsNavigationSnapshot.State.Unknown)
                assertThat(status.navigationHistory.value).isEmpty()

                chat.value = enabled.copy(mapsNavigationHistoryEnabled = false)
                runCurrent()
                listener.onNotificationPosted(navigationNotice("Continue straight"))
                assertThat(status.snapshot().observation?.instruction).isEqualTo("Continue straight")
                assertThat(status.navigationHistory.value).isEmpty()
            } finally {
                controller.destroy()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun navigationNotice(instruction: String): StatusBarNotification {
        val notice = Notification().apply {
            category = Notification.CATEGORY_NAVIGATION
            extras = Bundle().apply { putCharSequence(Notification.EXTRA_TITLE, instruction) }
        }
        return mockk {
            every { packageName } returns MAPS_PACKAGE
            every { key } returns "route"
            every { postTime } returns System.currentTimeMillis()
            every { isOngoing } returns true
            every { notification } returns notice
        }
    }

    class TestApplication : Application(), DependencyInjectionGraphOwner {
        override lateinit var graph: Any
    }
}

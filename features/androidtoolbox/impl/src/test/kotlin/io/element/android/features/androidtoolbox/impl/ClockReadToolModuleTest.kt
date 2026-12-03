/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidAppLaunch
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantToolApp
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.tests.testutils.testCoroutineDispatchers
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlarmManager

class ClockReadToolModuleTest : RobolectricTest() {
    private val app = AssistantToolApp("sample-clock", "example.clock", setOf(TIMER_CURRENT))
    private val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!sample:example.org"), voiceEnabled = true,
        toolApps = mapOf(CLOCK to listOf(app)))
    private val selected = MutableStateFlow<AssistantChat?>(chat)
    private val preferences = mockk<AppPreferencesStore> { every { getAssistantChatFlow() } returns selected }
    private val platformContext = ApplicationProvider.getApplicationContext<Context>()
    private val alarmManager = checkNotNull(platformContext.getSystemService(AlarmManager::class.java))
    private val context = mockk<Context> { every { getSystemService(AlarmManager::class.java) } returns alarmManager }
    private val listener = mockk<ToolboxAppNotificationListener>()
    private val session = ToolboxAppNotifications.Session(listener)
    private val notifications = mockk<ToolboxAppNotifications> {
        every { hasAccess() } returns true
        every { currentSession() } returns session
    }
    private val module = ClockReadToolModule(context, AndroidToolTargets(context, preferences), notifications)
    private val launcher = object : AndroidToolLauncher {
        override val permitsBackgroundActions = true
        override fun isInteractive() = false
        override fun isAppAvailable(packageName: String) = false
        override fun submit(action: AndroidAppLaunch): AndroidToolResult = error("Clock reads must never launch an app")
        override fun submitIntent(intent: Intent, selectedPackage: String?): AndroidToolResult = error("Clock reads must never send an intent")
    }
    private val empty = JsonObject(emptyMap())

    @Test
    fun `next alarm reports the Android timestamp without changing the registered alarm`() = runTest {
        val triggerAtMs = System.currentTimeMillis() + 60_000L
        val action = PendingIntent.getBroadcast(platformContext, 1, Intent("example.clock.ALARM"), PendingIntent.FLAG_IMMUTABLE)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMs, action), action)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        var grants = setOf(CLOCK, ALARM_NEXT)
        val result = execute(ALARM_NEXT) { grants } as AndroidToolResult.Success
        assertThat(result.payload.keys).containsExactly("source", "status", "observedAtMs", "triggerAtMs")
        assertThat(result.payload["source"]).isEqualTo(JsonPrimitive("android_alarm_manager"))
        assertThat(result.payload["status"]).isEqualTo(JsonPrimitive("scheduled"))
        assertThat(result.payload["triggerAtMs"]).isEqualTo(JsonPrimitive(triggerAtMs))
        assertThat(shadowOf(alarmManager).scheduledAlarms).hasSize(1)
        val canDisclose = checkNotNull(result.canDisclose)
        assertThat(canDisclose()).isTrue()
        grants = setOf(CLOCK)
        assertThat(canDisclose()).isFalse()
    }

    @Test
    fun `null alarm is different from unavailable and cannot accept a write argument`() = runTest {
        val result = execute(ALARM_NEXT) as AndroidToolResult.Success
        assertThat(result.payload["status"]).isEqualTo(JsonPrimitive("none_reported"))
        assertThat(result.payload["triggerAtMs"]).isNull()
        assertThat(execute(ALARM_NEXT, buildJsonObject { put("minutes", 10) }).reason()).isEqualTo(AndroidToolResult.Reason.INVALID_PARAMS)
        every { context.getSystemService(AlarmManager::class.java) } returns null
        assertThat(execute(ALARM_NEXT).reason()).isEqualTo(AndroidToolResult.Reason.NOT_AVAILABLE)
    }

    @Test
    fun `countdowns are ordered by deadline and use published time only as provenance`() {
        val foreign = mockk<StatusBarNotification> { every { packageName } returns "example.other.clock" }
        val workProfile = mockk<StatusBarNotification> {
            every { packageName } returns app.packageName
            every { user } returns mockk<UserHandle>()
        }
        val active = arrayOf(
            notification(1500, 330, countdown = true),
            notification(1250, 470, countdown = true),
            notification(1400, 420, countdown = false),
            notification(1200, 410, chronometer = false),
            notification(950, 340),
            notification(1600, 300, flags = Notification.FLAG_GROUP_SUMMARY),
            notification(1700, 310, visibility = Notification.VISIBILITY_SECRET),
            foreign,
            workProfile,
        )
        val items = readTimerCountdowns(active, app.packageName, 1000)
        assertThat(items).containsExactly(
            buildJsonObject {
                put("endsAtMs", 1250)
                put("remainingMs", 250)
                put("postedAtMs", 470)
            },
            buildJsonObject {
                put("endsAtMs", 1500)
                put("remainingMs", 500)
                put("postedAtMs", 330)
            },
        ).inOrder()
        verify(exactly = 0) { foreign.notification }
        verify(exactly = 0) { workProfile.notification }
    }

    @Test
    fun `timer results are bounded and notification and app grants are revalidated before disclosure`() = runTest {
        val future = System.currentTimeMillis() + 120_000L
        every { listener.activeNotifications } returns Array(9) { notification(future + it, 1L) }
        val result = execute(TIMER_CURRENT, buildJsonObject { put("app", app.alias) }) as AndroidToolResult.Success
        assertThat(result.payload["source"]).isEqualTo(JsonPrimitive("android_notification_countdown"))
        assertThat(result.payload["status"]).isEqualTo(JsonPrimitive("observed"))
        assertThat(result.payload["app"]).isEqualTo(JsonPrimitive(app.alias))
        assertThat(result.payload["timers"]?.jsonArray).hasSize(8)
        assertThat(result.payload["truncated"]).isEqualTo(JsonPrimitive(true))
        val canDisclose = checkNotNull(result.canDisclose)
        assertThat(canDisclose()).isTrue()
        selected.value = chat.copy(toolApps = mapOf(CLOCK to listOf(app.copy(enabled = false))))
        assertThat(canDisclose()).isFalse()
        selected.value = chat
        every { notifications.currentSession() } returns ToolboxAppNotifications.Session(listener)
        assertThat(canDisclose()).isFalse()
        every { notifications.currentSession() } returns session
        every { notifications.hasAccess() } returns false
        assertThat(canDisclose()).isFalse()
    }

    @Test
    fun `no countdown is unknown while permission loss and disconnected listener are distinct`() = runTest {
        every { listener.activeNotifications } returns emptyArray()
        val result = execute(TIMER_CURRENT) as AndroidToolResult.Success
        assertThat(result.payload["status"]).isEqualTo(JsonPrimitive("unknown"))
        assertThat(result.payload["timers"]?.jsonArray).isEmpty()
        every { notifications.currentSession() } returns null
        assertThat(execute(TIMER_CURRENT).reason()).isEqualTo(AndroidToolResult.Reason.NOT_AVAILABLE)
        every { notifications.hasAccess() } returns false
        assertThat(execute(TIMER_CURRENT).reason()).isEqualTo(AndroidToolResult.Reason.PERMISSION_REQUIRED)
    }

    @Test
    fun `timer grant cannot be borrowed from an alarm action or another clock`() = runTest {
        val other = AssistantToolApp("other-clock", "example.other.clock", setOf("clock.timer.set"))
        selected.value = chat.copy(toolApps = mapOf(CLOCK to listOf(app, other)))
        assertThat(execute(TIMER_CURRENT, buildJsonObject { put("app", other.alias) }).reason()).isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        assertThat(execute(TIMER_CURRENT) { setOf(CLOCK, ALARM_NEXT) }.reason())
            .isEqualTo(AndroidToolResult.Reason.NOT_AUTHORIZED)
        assertThat(execute(TIMER_CURRENT, buildJsonObject { put("seconds", 60) }).reason()).isEqualTo(AndroidToolResult.Reason.INVALID_PARAMS)
        verify(exactly = 0) { listener.activeNotifications }
    }

    private suspend fun TestScope.execute(
        command: String,
        params: JsonObject = empty,
        grants: suspend () -> Set<String> = { setOf(CLOCK, command) },
    ) = DefaultAndroidToolbox(setOf(module), testCoroutineDispatchers()).execute(command, params, launcher, grants)

    private fun AndroidToolResult.reason() = (this as AndroidToolResult.Failure).reason

    private fun notification(
        endsAtMs: Long,
        publishedAtMs: Long,
        chronometer: Boolean = true,
        countdown: Boolean = true,
        flags: Int = 0,
        visibility: Int = Notification.VISIBILITY_PRIVATE,
    ): StatusBarNotification {
        val item = Notification().apply {
            `when` = endsAtMs
            this.flags = flags
            this.visibility = visibility
            extras = Bundle().apply {
                putBoolean(Notification.EXTRA_SHOW_CHRONOMETER, chronometer)
                putBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, countdown)
                putString(Notification.EXTRA_TITLE, "Private title")
            }
        }
        return mockk {
            every { packageName } returns app.packageName
            every { user } returns Process.myUserHandle()
            every { postTime } returns publishedAtMs
            every { notification } returns item
        }
    }
}

private const val CLOCK = AndroidToolCapabilities.CLOCK
private const val ALARM_NEXT = AndroidToolCapabilities.CLOCK_ALARM_NEXT
private const val TIMER_CURRENT = AndroidToolCapabilities.CLOCK_TIMER_CURRENT

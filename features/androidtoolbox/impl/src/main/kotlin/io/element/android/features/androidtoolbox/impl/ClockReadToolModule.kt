/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.AlarmManager
import android.app.Notification
import android.content.Context
import android.os.Process
import android.service.notification.StatusBarNotification
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.libraries.di.annotations.ApplicationContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@ContributesIntoSet(AppScope::class)
class ClockReadToolModule @Inject constructor(
    @ApplicationContext private val context: Context,
    private val targets: AndroidToolTargets,
    private val notifications: ToolboxAppNotifications,
) : AndroidToolModule {
    override val capability = AndroidToolCapabilities.CLOCK
    override val definitions = listOf(
        AndroidToolDefinition(
            ALARM_NEXT, "Next system alarm", parameterSchema(), requiresForeground = false,
            activityLabel = R.string.screen_assistant_toolbox_alarm_next,
        ),
        AndroidToolDefinition(
            TIMER_CURRENT, "Clock app countdowns", parameterSchema(mapOf("app" to appAliasSchema)),
            requiresForeground = false, requiresTargetApp = true,
            activityLabel = R.string.screen_assistant_toolbox_timer_list,
        ),
    )

    override fun isAvailable(launcher: AndroidToolLauncher) = true

    override suspend fun execute(
        command: String,
        params: JsonObject,
        launcher: AndroidToolLauncher,
        grants: suspend () -> Set<String>,
    ): AndroidToolResult = when (command) {
        ALARM_NEXT -> if (params.isEmpty()) nextAlarm(grants) else invalidToolParameters()
        TIMER_CURRENT -> {
            val alias = params.appAlias()
            if (params.isNotEmpty() && (params.size != 1 || alias == null)) invalidToolParameters() else timers(alias, grants)
        }
        else -> failure(AndroidToolResult.Reason.UNKNOWN_COMMAND, "Unknown Android clock read.")
    }

    private suspend fun nextAlarm(grants: suspend () -> Set<String>): AndroidToolResult {
        val chat = targets.selectedChat() ?: return unavailableToolConsent()
        if (grants().isEmpty()) return unavailableToolConsent()
        val manager = context.getSystemService(AlarmManager::class.java)
            ?: return failure(AndroidToolResult.Reason.NOT_AVAILABLE, "The Android alarm service is unavailable.")
        val alarm = try {
            manager.nextAlarmClock
        } catch (_: SecurityException) {
            return failure(AndroidToolResult.Reason.PERMISSION_REQUIRED, "Android denied access to the next alarm.")
        }
        val observedAtMs = System.currentTimeMillis()
        return AndroidToolResult.Success(buildJsonObject {
            put("status", if (alarm == null) "none_reported" else "scheduled")
            put("source", "android_alarm_manager")
            put("observedAtMs", observedAtMs)
            alarm?.let { put("triggerAtMs", it.triggerTime) }
        }) {
            targets.selectedChat()?.hasSameTargetAs(chat) == true
        }
    }

    private suspend fun timers(alias: String?, grants: suspend () -> Set<String>): AndroidToolResult {
        val chat = targets.selectedChat() ?: return unavailableToolConsent()
        val choice = chat.chooseToolApp(capability, TIMER_CURRENT, alias)
        if (choice is AppChoice.Denied) return choice.error
        val app = (choice as AppChoice.Selected).app
        if (grants().isEmpty()) return unavailableToolConsent()
        if (!notifications.hasAccess()) return notificationPermission()
        val session = notifications.currentSession()
            ?: return failure(AndroidToolResult.Reason.NOT_AVAILABLE, "The dedicated notification listener is disconnected.")
        val active = try {
            session.listener.activeNotifications
        } catch (_: SecurityException) {
            return notificationPermission()
        } ?: return failure(AndroidToolResult.Reason.NOT_AVAILABLE, "Android could not read active notifications.")
        val observedAtMs = System.currentTimeMillis()
        val timers = readTimerCountdowns(active, app.packageName, observedAtMs)
        return AndroidToolResult.Success(buildJsonObject {
            put("source", "android_notification_countdown")
            put("app", app.alias)
            put("observedAtMs", observedAtMs)
            put("status", if (timers.isEmpty()) "unknown" else "observed")
            put("timers", JsonArray(timers.take(MAX_TIMERS)))
            if (timers.size > MAX_TIMERS) put("truncated", true)
        }) {
            val current = targets.selectedChat()
            notifications.hasAccess() && notifications.currentSession() === session && current?.hasSameTargetAs(chat) == true &&
                current.chooseToolApp(capability, TIMER_CURRENT, alias) == choice
        }
    }

    private fun notificationPermission() =
        failure(AndroidToolResult.Reason.PERMISSION_REQUIRED, "Allow Element's app notification access in Android.")
}

private const val MAX_TIMERS = 8
private const val ALARM_NEXT = AndroidToolCapabilities.CLOCK_ALARM_NEXT
private const val TIMER_CURRENT = AndroidToolCapabilities.CLOCK_TIMER_CURRENT

internal fun readTimerCountdowns(active: Array<StatusBarNotification>, packageName: String, observedAtMs: Long): List<JsonObject> = active
    .asSequence()
    .filter { it.packageName == packageName && it.user == Process.myUserHandle() }
    .mapNotNull { item ->
        val notification = item.notification
        if (notification.visibility == Notification.VISIBILITY_SECRET || notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) {
            return@mapNotNull null
        }
        val extras = notification.extras ?: return@mapNotNull null
        if (!extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) || !extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)) {
            return@mapNotNull null
        }
        val end = notification.`when`
        if (end <= observedAtMs) return@mapNotNull null
        end to item.postTime
    }
    .sortedBy { (end, _) -> end }
    .take(MAX_TIMERS + 1)
    .map { (end, posted) ->
        buildJsonObject {
            put("endsAtMs", end)
            put("remainingMs", end - observedAtMs)
            put("postedAtMs", posted)
        }
    }
    .toList()

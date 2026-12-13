/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Instances
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.libraries.core.coroutine.CoroutineDispatchers
import io.element.android.libraries.di.annotations.ApplicationContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class AndroidToolCalendar(val id: Long, val label: String)

@Inject
class ToolboxCalendars(@ApplicationContext private val context: Context, private val dispatchers: CoroutineDispatchers) {
    fun hasAccess() = context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    suspend fun candidates(): List<AndroidToolCalendar> = withContext(dispatchers.io) {
        if (!hasAccess()) return@withContext emptyList()
        try {
            context.contentResolver.query(Calendars.CONTENT_URI, arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME), null, null, null)?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(AndroidToolCalendar(cursor.getLong(0), cursor.getString(1).orEmpty()))
                }
            }.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    internal suspend fun events(ids: Set<Long>, startMs: Long, endMs: Long, limit: Int): List<JsonObject>? = withContext(dispatchers.io) {
        val uri = Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, startMs)
            ContentUris.appendId(this, endMs)
        }.build()
        val columns = arrayOf(Instances.CALENDAR_ID, Instances.BEGIN, Instances.END, Instances.TITLE, Instances.EVENT_LOCATION, Instances.ALL_DAY)
        val where = "${Instances.CALENDAR_ID} IN (${ids.joinToString(",") { "?" }})"
        context.contentResolver.query(uri, columns, where, ids.map(Long::toString).toTypedArray(), "${Instances.BEGIN} ASC")?.use { cursor ->
            buildList {
                while (size < limit && cursor.moveToNext()) {
                    if (cursor.getLong(0) !in ids) continue
                    add(buildJsonObject {
                        put("startMs", cursor.getLong(1))
                        put("endMs", cursor.getLong(2))
                        cursor.getString(3)?.take(240)?.let { put("title", it) }
                        cursor.getString(4)?.take(240)?.let { put("location", it) }
                        put("allDay", cursor.getInt(5) != 0)
                    })
                }
            }
        }
    }
}

@ContributesIntoSet(AppScope::class)
class CalendarReadToolModule @Inject constructor(private val calendars: ToolboxCalendars, private val targets: AndroidToolTargets) : AndroidToolModule {
    override val capability = AndroidToolCapabilities.CALENDAR
    override val definitions = listOf(AndroidToolDefinition(
        "calendar.events.list", "Approved events (Unix ms)",
        parameterSchema(mapOf("startMs" to integerSchema(1, MAX_CALENDAR_TIME), "endMs" to integerSchema(1, MAX_CALENDAR_TIME),
            "limit" to integerSchema(1, 40)), "startMs", "endMs"),
        requiresForeground = false,
        activityLabel = R.string.screen_assistant_toolbox_calendar_list,
    ))
    override fun isAvailable(launcher: AndroidToolLauncher) = true

    override suspend fun execute(command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>): AndroidToolResult {
        if (params.keys.any { it !in setOf("startMs", "endMs", "limit") }) return invalidToolParameters()
        val start = params.integerField("startMs")?.takeIf { it in 1..MAX_CALENDAR_TIME } ?: return invalidToolParameters()
        val end = params.integerField("endMs")?.takeIf { it in (start + 1)..MAX_CALENDAR_TIME && it - start <= 31 * 86_400_000L }
            ?: return invalidToolParameters()
        val limit = if ("limit" in params) params.integerField("limit")?.takeIf { it in 1L..40L }?.toInt() ?: return invalidToolParameters() else 20
        if (!calendars.hasAccess()) return permission()
        val chat = targets.selectedChat() ?: return unavailableToolConsent()
        val ids = chat.toolCalendarIds
        if (ids.isEmpty()) return failure(AndroidToolResult.Reason.NOT_AUTHORIZED, "Select the calendars to share in Element.")
        if (ids.size > 100 || grants().isEmpty()) return unavailableToolConsent()
        val events = try { calendars.events(ids, start, end, limit) } catch (_: SecurityException) { return permission() }
            ?: return failure(AndroidToolResult.Reason.NOT_AVAILABLE, "The Android calendar provider is unavailable.")
        val bounded = events.withinToolboxResultBudget()
        return AndroidToolResult.Success(buildJsonObject {
            put("source", "android_calendar_provider")
            put("observedAtMs", System.currentTimeMillis())
            put("events", bounded)
            if (bounded.size < events.size) put("truncated", true)
        }) {
            val current = targets.selectedChat()
            calendars.hasAccess() && current?.hasSameTargetAs(chat) == true && current.toolCalendarIds.containsAll(ids)
        }
    }

    private fun permission() = failure(AndroidToolResult.Reason.PERMISSION_REQUIRED, "Allow calendar reading for Element in Android.")
}

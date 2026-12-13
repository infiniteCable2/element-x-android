/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.di.annotations.ApplicationContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@ContributesTo(AppScope::class)
interface ToolboxAppNotificationBindings {
    fun toolboxAppNotifications(): ToolboxAppNotifications
}

class ToolboxAppNotificationListener : NotificationListenerService() {
    private val store by lazy { bindings<ToolboxAppNotificationBindings>().toolboxAppNotifications() }

    override fun onListenerConnected() { store.attach(this) }
    override fun onListenerDisconnected() { store.detach(this) }
    override fun onDestroy() {
        store.detach(this)
        super.onDestroy()
    }
}

@SingleIn(AppScope::class)
@Inject
class ToolboxAppNotifications(@ApplicationContext private val context: Context) {
    @Volatile private var session: Session? = null
    @Synchronized internal fun attach(service: ToolboxAppNotificationListener) { session = Session(service) }
    @Synchronized internal fun detach(service: ToolboxAppNotificationListener) { if (session?.listener === service) session = null }

    internal fun currentSession() = session
    internal class Session(val listener: ToolboxAppNotificationListener)

    internal fun hasAccess() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 &&
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(ComponentName(context, ToolboxAppNotificationListener::class.java)) == true
}

@ContributesIntoSet(AppScope::class)
class AppNotificationToolModule @Inject constructor(
    private val notifications: ToolboxAppNotifications,
    private val targets: AndroidToolTargets,
) : AndroidToolModule {
    override val capability = AndroidToolCapabilities.NOTIFICATIONS
    override val definitions = listOf(AndroidToolDefinition(
        "android.notifications.read", "Approved app notifications",
        parameterSchema(mapOf("app" to appAliasSchema, "limit" to integerSchema(1, 8))),
        requiresForeground = false,
        requiresTargetApp = true,
        activityLabel = R.string.screen_assistant_toolbox_notifications_read,
    ))
    override fun isAvailable(launcher: AndroidToolLauncher) = true

    override suspend fun execute(command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>): AndroidToolResult {
        val alias = params.appAlias()
        if (params.keys.any { it != "app" && it != "limit" } || "app" in params && alias == null) return invalidToolParameters()
        val limit = if ("limit" in params) params.integerField("limit")?.takeIf { it in 1L..8L }?.toInt() ?: return invalidToolParameters() else 5
        val chat = targets.selectedChat() ?: return unavailableToolConsent()
        val choice = chat.chooseToolApp(capability, command, alias)
        if (choice is AppChoice.Denied) return choice.error
        val target = (choice as AppChoice.Selected).app
        if (grants().isEmpty()) return unavailableToolConsent()
        if (!notifications.hasAccess()) return permission()
        val session = notifications.currentSession()
            ?: return failure(AndroidToolResult.Reason.NOT_AVAILABLE, "The dedicated notification listener is disconnected.")
        val active = try { session.listener.activeNotifications } catch (_: SecurityException) { return permission() }
            ?: return failure(AndroidToolResult.Reason.NOT_AVAILABLE, "Android could not read active notifications.")
        val items = readAppNotifications(active, target.packageName, limit)
        val bounded = items.withinToolboxResultBudget()
        return AndroidToolResult.Success(buildJsonObject {
            put("source", "android_notification")
            put("app", target.alias)
            put("observedAtMs", System.currentTimeMillis())
            put("items", bounded)
            if (bounded.size < items.size) put("truncated", true)
        }) {
            val current = targets.selectedChat()
            notifications.hasAccess() && notifications.currentSession() === session && current?.hasSameTargetAs(chat) == true &&
                current.chooseToolApp(capability, command, alias) == choice
        }
    }

    private fun permission() = failure(AndroidToolResult.Reason.PERMISSION_REQUIRED, "Allow Element's app notification access in Android.")
}

internal fun readAppNotifications(active: Array<StatusBarNotification>, packageName: String, limit: Int): List<JsonObject> = active.asSequence()
    .filter { it.packageName == packageName }
    .sortedByDescending { it.postTime }
    .mapNotNull { item ->
        val notification = item.notification
        if (notification.visibility == Notification.VISIBILITY_SECRET || notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) {
            return@mapNotNull null
        }
        val title = notification.text(Notification.EXTRA_TITLE)
        val text = notification.text(Notification.EXTRA_TEXT)
        if (title == null && text == null) return@mapNotNull null
        buildJsonObject {
            put("postedAtMs", item.postTime)
            title?.let { put("title", it) }
            text?.let { put("text", it) }
        }
    }.take(limit).toList()

private fun Notification.text(key: String) = runCatching { extras?.getCharSequence(key)?.take(240)?.toString() }.getOrNull()
    ?.replace(Regex("[\\p{Cc}\\p{Cf}]"), " ")?.trim()?.takeIf { it.isNotEmpty() }

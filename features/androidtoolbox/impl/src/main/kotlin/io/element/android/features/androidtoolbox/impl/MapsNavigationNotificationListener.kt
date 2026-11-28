/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.Notification
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@ContributesTo(AppScope::class)
interface MapsNavigationListenerBindings {
    fun mapsNavigationStatus(): MapsNavigationStatus
    fun preferencesStore(): AppPreferencesStore
}

class MapsNavigationNotificationListener : NotificationListenerService() {
    private val bindings by lazy { bindings<MapsNavigationListenerBindings>() }
    private val status get() = bindings.mapsNavigationStatus()
    private var subscription: Job? = null

    override fun onListenerConnected() {
        stopObserving()
        subscription = CoroutineScope(Dispatchers.Main.immediate).launch {
            var currentSelection: Selection? = null
            bindings.preferencesStore().getAssistantChatFlow()
                .map { chat ->
                    chat?.takeIf { it.toolboxEnabled }?.let { selected ->
                        Selection(
                            selected.sessionId to selected.roomId,
                            AndroidToolCapabilities.MAPS_NAVIGATION_STATUS in selected.toolCapabilities &&
                                AndroidToolCapabilities.MAPS_DISABLED !in selected.toolCapabilities,
                            selected.mapsNavigationHistoryEnabled,
                        )
                    }
                }
                .distinctUntilChanged()
                .collect { selection ->
                    val previous = currentSelection
                    currentSelection = selection
                    val statusChanged = previous?.statusTarget != selection?.statusTarget
                    val historyChanged = previous?.historyTarget != selection?.historyTarget
                    if (statusChanged) status.notifications.invalidate()
                    if (historyChanged) {
                        status.history.stop()
                    } else if (previous?.statusTarget != null && selection?.statusTarget == null) {
                        status.history.clearRoute()
                    }
                    val startStatus = statusChanged && selection?.statusTarget != null
                    val startHistory = historyChanged && selection?.historyTarget != null
                    if ((startStatus || startHistory) && hasAccess()) {
                        val active = runCatching { activeNotifications }.getOrNull()?.asList()
                        val observedAtMs = System.currentTimeMillis()
                        if (startStatus) {
                            status.notifications.replaceActive(active, { it.packageName }, { it.key }) { entry ->
                                entry.validNavigation()?.let { it.navigationObservation(observedAtMs, entry.postTime) }
                            }
                        }
                        if (startHistory) {
                            status.history.start(active, { it.packageName }, { it.key }) { entry ->
                                entry.validNavigation()?.let { notice ->
                                    notice.navigationObservation(observedAtMs, entry.postTime).historyEntry(notice)
                                }
                            }
                        }
                    }
                }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val packageName = sbn.packageName
        if (packageName != MAPS_PACKAGE || !hasAccess()) return
        val notice by lazy(LazyThreadSafetyMode.NONE) { sbn.validNavigation() }
        val observedAtMs = System.currentTimeMillis()
        val observation by lazy(LazyThreadSafetyMode.NONE) { notice?.navigationObservation(observedAtMs, sbn.postTime) }
        status.notifications.posted(packageName, { sbn.key }) { observation }
        status.history.posted(packageName, { sbn.key }) { notice?.let { observation?.historyEntry(it) } }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        val packageName = sbn.packageName
        if (packageName != MAPS_PACKAGE || !hasAccess()) return
        status.notifications.removed(packageName) { sbn.key }
        status.history.removed(packageName) { sbn.key }
    }

    override fun onListenerDisconnected() {
        stopObserving()
    }

    override fun onDestroy() {
        stopObserving()
        super.onDestroy()
    }

    private fun hasAccess(): Boolean = status.hasAndroidAccess().also { if (!it) status.invalidate() }

    private fun stopObserving() {
        subscription?.cancel()
        subscription = null
        status.invalidate()
    }

    private fun StatusBarNotification.validNavigation(): Notification? {
        val notice = notification
        if (notice.category != Notification.CATEGORY_NAVIGATION || notice.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        if (!isOngoing && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || notice.channelId != "1_foreground_1")) return null
        return notice
    }

    private fun Notification.navigationObservation(observedAtMs: Long, notificationPostedAtMs: Long): MapsNavigationObservation {
        // An unreadable extra must not erase an otherwise recognised navigation notification.
        val title = runCatching { extras?.getCharSequence(Notification.EXTRA_TITLE) }.getOrNull()
        val subText = runCatching { extras?.getCharSequence(Notification.EXTRA_SUB_TEXT) }.getOrNull()
        return normalizeMapsNavigation(observedAtMs, notificationPostedAtMs, title, subText, readMapsNavigationProgress(extras))
    }

    private fun MapsNavigationObservation.historyEntry(notice: Notification) = MapsNavigationHistoryEntry(
        instruction = instruction,
        arrivalTime = arrivalTime,
        actionType = readMapsHistoryActionType(notice.extras),
        observedAtMs = observedAtMs,
        notificationPostedAtMs = notificationPostedAtMs,
        progress = progress,
    )

    private data class Selection(val target: Pair<SessionId, RoomId>, val shareStatus: Boolean, val keepHistory: Boolean) {
        val statusTarget get() = target.takeIf { shareStatus }
        val historyTarget get() = target.takeIf { keepHistory }
    }
}

@Suppress("DEPRECATION") // The untyped getter lets us confirm the observed value is already an Int.
internal fun readMapsHistoryActionType(extras: Bundle?): Int? =
    runCatching { extras?.get("android.ongoingActivityNoti.actionType") as? Int }.getOrNull()

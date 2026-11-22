/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.SystemClock
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.libraries.di.annotations.AppCoroutineScope
import io.element.android.libraries.di.annotations.ApplicationContext
import kotlinx.coroutines.CoroutineScope

@SingleIn(AppScope::class)
@Inject
class MapsNavigationStatus(
    @ApplicationContext private val context: Context,
    @AppCoroutineScope scope: CoroutineScope,
) {
    internal val notifications = MapsNavigationNotifications()
    internal val history = MapsNavigationHistory(scope, SystemClock::elapsedRealtime)
    val navigationHistory = history.entries

    fun hasAndroidAccess(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 &&
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager?.isNotificationListenerAccessGranted(ComponentName(context, MapsNavigationNotificationListener::class.java)) == true
        }.getOrDefault(false)

    fun invalidate() {
        notifications.invalidate()
        history.stop()
    }

    fun refreshLocalHistory(): Boolean = hasAndroidAccess().also { granted ->
        if (granted) history.expire() else invalidate()
    }

    internal fun snapshot(): MapsNavigationSnapshot {
        if (!hasAndroidAccess()) invalidate()
        return notifications.snapshot()
    }
}

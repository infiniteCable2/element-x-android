/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.push.api.push

import io.element.android.libraries.matrix.api.notification.NotificationData

fun interface AssistantNodePushHandler {
    suspend fun enqueueWake(event: NotificationData)
}

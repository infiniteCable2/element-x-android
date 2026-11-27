/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.appnav.session

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Keeps Matrix sync active for the account of the user-started Android Toolbox. */
@SingleIn(AppScope::class)
@Inject
class ToolboxSyncRequest {
    private val requestedSession = MutableStateFlow<SessionId?>(null)
    val session = requestedSession.asStateFlow()

    fun update(sessionId: SessionId?) {
        requestedSession.value = sessionId
    }
}

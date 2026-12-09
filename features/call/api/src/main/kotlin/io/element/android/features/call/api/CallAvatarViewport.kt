// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.call.api

import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.CoroutineScope

/** A call-scoped, verified encrypted channel to one assistant device. Dimensions are physical pixels. */
interface CallAvatarViewport : AutoCloseable {
    val tileId: String
    fun layout(width: Int, height: Int)
    fun hide() = layout(0, 0)
}

fun interface CallAvatarViewports {
    suspend fun open(scope: CoroutineScope, account: SessionId, room: RoomId, dot: Boolean): CallAvatarViewport?
}

/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2024, 2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.call.api

import android.os.Parcelable
import io.element.android.libraries.architecture.NodeInputs
import io.element.android.libraries.matrix.api.core.EventId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Parcelize
data class CallData(
    val sessionId: SessionId,
    val roomId: RoomId,
    val isAudioCall: Boolean,
    val answerTo: EventId? = null,
) : NodeInputs, Parcelable {
    // Every presentation gets a fresh owner, including a redial with identical navigation arguments.
    @IgnoredOnParcel
    val attempt = CallAttempt()

    // Keep the notification event reference out of diagnostics.
    override fun toString(): String = "CallData(sessionId=$sessionId, roomId=$roomId, isAudioCall=$isAudioCall)"
}

class CallAttempt internal constructor() {
    val generation = next.incrementAndGet()
    private val ended = AtomicBoolean()

    val isEnded: Boolean get() = ended.get()

    fun end(): Boolean = ended.compareAndSet(false, true)

    private companion object {
        val next = AtomicLong()
    }
}

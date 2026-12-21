/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2024, 2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.call.impl.utils

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import io.element.android.features.call.api.CallAttempt
import io.element.android.features.call.api.CurrentCall
import io.element.android.features.call.api.CurrentCallService
import io.element.android.features.call.api.CurrentCallTracker
import kotlinx.coroutines.flow.MutableStateFlow

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class, binding = binding<CurrentCallService>())
@ContributesBinding(AppScope::class, binding = binding<CurrentCallTracker>())
class DefaultCurrentCallService : CurrentCallService, CurrentCallTracker {
    override val currentCall = MutableStateFlow<CurrentCall>(CurrentCall.None)

    private var active: CallAttempt? = null
    private var latestGeneration = 0L

    @Synchronized
    override fun onCallStarted(call: CurrentCall, owner: CallAttempt) {
        if (owner.isEnded || owner.generation <= latestGeneration) return
        latestGeneration = owner.generation
        active = owner
        currentCall.value = call
    }

    @Synchronized
    override fun onCallEnded(owner: CallAttempt?): Boolean {
        if (active !== owner) return false
        active = null
        currentCall.value = CurrentCall.None
        return true
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.model.virtual

import io.element.android.features.messages.impl.timeline.activity.ProgressPhase

internal data class TimelineActivityModel(val phase: ProgressPhase) : TimelineItemVirtualModel {
    override val type = "assistant_progress"
}

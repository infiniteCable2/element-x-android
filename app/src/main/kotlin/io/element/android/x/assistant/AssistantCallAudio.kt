/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import io.element.android.call.api.ElementCallData
import io.element.android.features.callnative.impl.AssistantOpeningCapture
import kotlinx.coroutines.flow.Flow

internal data class AssistantCallAudio(
    val callData: ElementCallData,
    val openingCapture: AssistantOpeningCapture? = null,
    val openingMicrophoneReady: Flow<Boolean>? = null,
)

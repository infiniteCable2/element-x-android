/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import io.element.android.call.api.ElementCallData
import io.element.android.call.api.rtc.id.RoomId

internal fun createAssistantCallAudio(roomId: RoomId, allowOpeningCapture: Boolean): AssistantCallAudio {
    return AssistantCallAudio(ElementCallData(roomId = roomId, isAudioCall = true, isStartingCall = true))
}

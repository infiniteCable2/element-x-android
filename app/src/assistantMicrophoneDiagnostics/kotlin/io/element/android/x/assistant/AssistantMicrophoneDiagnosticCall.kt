/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import io.element.android.call.api.ElementCallData

internal fun ElementCallData.withMicrophoneDiagnostic(attempt: AssistantMicrophoneDiagnosticAttempt?): ElementCallData {
    if (attempt == null) return this
    return copy(onMicrophoneDiagnosticWindow = {
        attempt.recordWindow(
            it.startElapsedRealtimeMs,
            "duration_ms=${it.durationMs} captured=${it.completeFrames} quiet=${it.quietFrames} " +
                "short_reads=${it.shortReads} read_errors=${it.readErrors} longest_read_ms=${it.longestReadMs} " +
                "suppressed=${it.suppressedFrames} no_track=${it.missingTrackFrames} submitted=${it.submittedFrames} " +
                "submit_errors=${it.submissionErrors} input_type=${it.inputDeviceType} android_silenced=${it.androidSilenced}"
        )
    })
}

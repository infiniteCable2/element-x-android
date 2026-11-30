/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AssistantMicrophoneDiagnosticsTest {
    @Test
    fun `report keeps the opening and recent windows and ignores late updates`() {
        val attempt = AssistantMicrophoneDiagnosticAttempt(false, "2026-01-01T12:00:00Z", 0)
        repeat(140) { attempt.recordWindow(it * 1_000L, "synthetic") }
        val report = attempt.finish()
        attempt.recordWindow(140_000L, "late")

        assertThat(report).contains("trigger=manual")
        assertThat(report.lineSequence().toList()).containsAtLeast("0ms synthetic", "9000ms synthetic", "139000ms synthetic")
        assertThat(report.lineSequence().toList()).doesNotContain("10000ms synthetic")
        assertThat(report).contains("Omitted audio windows: 10")
        assertThat(attempt.finish()).isEqualTo(report)
    }
}

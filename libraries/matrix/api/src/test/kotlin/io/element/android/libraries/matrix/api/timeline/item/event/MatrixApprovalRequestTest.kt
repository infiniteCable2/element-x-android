/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.api.timeline.item.event

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class MatrixApprovalRequestTest {
    private val request = """{"version":1,"type":"approval.request","state":"pending","kind":"exec","id":"r1","title":"Review","commandText":"df -h","expiresAtMs":1234,"allowedDecisions":["allow-once","deny"]}"""

    private fun message(metadata: String) = """{"type":"m.room.message","content":{"msgtype":"m.text","com.openclaw.approval":$metadata}}"""

    @Test
    fun `reads identical command and choices from both envelopes`() {
        val result = MatrixApprovalRequest.fromEventJson(message(request))
        assertThat(result?.commandText).isEqualTo("df -h")
        assertThat(result?.allowedDecisions).containsExactly(ApprovalDecision.AllowOnce, ApprovalDecision.Deny).inOrder()
        assertThat(MatrixApprovalRequest.fromEventJson("""{"type":"com.openclaw.approval","content":$request}""")).isEqualTo(result)
    }

    @Test
    fun `ignores malformed or incompatible requests`() {
        listOf(
            "malformed com.openclaw.approval",
            message(request.replace("allow-once", "ask-agent")),
            message(request.replace("allow-once", "deny")),
            message(request.replace("1234", "\"1234\"")),
            message(request.replace("df -h", "")),
            message(request.replace("pending", "expired")),
            message(request.replace("\"version\":1", "\"version\":2")),
            """{"type":"m.room.encrypted","content":{"com.openclaw.approval":$request}}""",
        ).forEach { assertThat(MatrixApprovalRequest.fromEventJson(it)).isNull() }
    }
}

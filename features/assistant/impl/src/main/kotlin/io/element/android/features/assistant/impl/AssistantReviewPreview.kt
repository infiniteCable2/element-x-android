/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import io.element.android.features.assistant.api.AgentQuestion
import io.element.android.features.assistant.api.ApprovalKind
import io.element.android.features.assistant.api.ApprovalRef
import io.element.android.features.assistant.api.ApprovalReview
import io.element.android.features.assistant.api.OperatorPublicIdentity
import io.element.android.features.assistant.api.QuestionField
import io.element.android.features.assistant.api.QuestionOption
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.matrix.api.timeline.item.event.ApprovalDecision

internal class ReviewPreviewStates : PreviewParameterProvider<ConsoleContent> {
    private val ref = ApprovalRef("example", ApprovalKind.Exec)
    override val values = sequenceOf(
        ConsoleContent.Approval(
            ApprovalReview.Pending(
                ref,
                4_102_444_800_000L,
                "Check available storage",
                null,
                "df -h /data",
                null,
                null,
                "Build-PC",
                "Steffen",
                null,
                null,
                listOf(ApprovalDecision.AllowOnce, ApprovalDecision.Deny),
                emptySet(),
                null
            ),
            true,
        ),
        ConsoleContent.Approval(ApprovalReview.Closed(ref, ApprovalReview.Status.Denied, ApprovalDecision.Deny, "Steffen"), false),
        ConsoleContent.Question(
            AgentQuestion(
                "q",
                "Which route would you like to take?",
                "Steffen",
                4_102_444_800_000L,
                AgentQuestion.Status.Pending,
                listOf(QuestionField("route", null, "Choose a route", listOf(
                    QuestionOption("fast", "Fastest", "34 minutes"),
                    QuestionOption("quiet", "Scenic route", "42 minutes")
                ), false, false, false, false, false, false))
            ),
            true,
        ),
    ) + PairingStep.entries.asSequence().map { step ->
        ConsoleContent.Pair(OperatorPublicIdentity("Example fingerprint", "Example public key"), step)
    }
}

@Composable
@PreviewsDayNight
internal fun AssistantReviewPreview(@PreviewParameter(ReviewPreviewStates::class) state: ConsoleContent) = ElementPreview {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (state) {
            is ConsoleContent.Approval -> ApprovalPanel(state.review, state.canDecide) { _, _ -> }
            is ConsoleContent.Question -> QuestionPanel(state.question, state.canAnswer) { _, _ -> }
            is ConsoleContent.Pair -> PairOperator(state, {}, {}, {})
            else -> Unit
        }
    }
}

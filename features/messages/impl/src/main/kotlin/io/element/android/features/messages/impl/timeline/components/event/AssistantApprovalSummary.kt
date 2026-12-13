/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.messages.impl.timeline.components.event

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.features.messages.impl.timeline.activity.LocalHistoryEntry
import io.element.android.features.messages.impl.timeline.activity.inspectAssistantEvent
import io.element.android.features.messages.impl.timeline.model.TimelineItem
import io.element.android.features.messages.impl.timeline.model.event.TimelineItemTextBasedContent
import io.element.android.features.messages.impl.timeline.model.event.TimelineItemUnknownContent
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.matrix.api.timeline.item.event.ApprovalDecision
import io.element.android.libraries.matrix.api.timeline.item.event.MatrixApprovalRequest
import io.element.android.libraries.matrix.api.timeline.item.event.MatrixAssistantNotice
import io.element.android.libraries.ui.strings.CommonStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.element.android.features.assistant.impl.R as AssistantStrings

@Composable
internal fun rememberAssistantNotice(event: TimelineItem.Event, assistantSender: String?): MatrixAssistantNotice? {
    if (assistantSender != event.senderId.value || event.isMine || event.eventId == null || event.forwarder != null) return null
    val content = event.content
    if (content !is TimelineItemTextBasedContent && content != TimelineItemUnknownContent) return null
    if (content is TimelineItemTextBasedContent && content.isEdited) return null
    val inspected = LocalHistoryEntry.current
    if (inspected?.event === event) return inspected.notice
    return key(event) {
        val request by produceState<MatrixAssistantNotice?>(null) {
            value = withContext(Dispatchers.Default) {
                inspectAssistantEvent(event, null).notice
            }
        }
        request
    }
}

@Composable
internal fun AssistantApprovalSummary(request: MatrixApprovalRequest, originalBody: String?, modifier: Modifier = Modifier, onReview: () -> Unit = {}) {
    var expanded by remember(request, originalBody) { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .background(ElementTheme.colors.bgCanvasDefault, shape)
            .border(1.dp, ElementTheme.colors.borderDisabled, shape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(CompoundIcons.Lock(), contentDescription = null, tint = ElementTheme.colors.textActionAccent)
            Text(
                text = stringResource(CommonStrings.screen_assistant_approval_heading),
                color = ElementTheme.colors.textSecondary,
                style = ElementTheme.typography.fontBodySmRegular,
            )
        }
        Text(request.title, color = ElementTheme.colors.textPrimary, style = ElementTheme.typography.fontBodyLgMedium)
        request.target?.let { Text(it, color = ElementTheme.colors.textSecondary, style = ElementTheme.typography.fontBodyMdRegular) }
        request.description?.takeUnless { it == request.title || it == request.commandText }?.let {
            Text(it, color = ElementTheme.colors.textPrimary, style = ElementTheme.typography.fontBodyMdRegular)
        }
        request.commandText?.let { command ->
            SelectionContainer {
                Text(
                    text = command,
                    modifier = Modifier.background(ElementTheme.colors.bgSubtleSecondary, RoundedCornerShape(6.dp)).padding(8.dp),
                    fontFamily = FontFamily.Monospace,
                    color = ElementTheme.colors.textPrimary,
                    style = ElementTheme.typography.fontBodyMdRegular,
                )
            }
        }
        TextButton(onClick = onReview) {
            Text(stringResource(AssistantStrings.string.screen_assistant_review), color = ElementTheme.colors.textActionAccent)
            Icon(CompoundIcons.ChevronRight(), contentDescription = null, tint = ElementTheme.colors.textActionAccent)
        }
        originalBody?.takeIf(String::isNotBlank)?.let { body ->
            TextButton(onClick = { expanded = !expanded }) {
                Text(
                    stringResource(
                        if (expanded) CommonStrings.screen_assistant_approval_hide_original else CommonStrings.screen_assistant_approval_show_original
                    )
                )
            }
            if (expanded) {
                SelectionContainer { Text(text = body, style = ElementTheme.typography.fontBodyMdRegular) }
            }
        }
    }
}

@PreviewsDayNight
@Composable
internal fun AssistantApprovalSummaryPreview() = ElementPreview {
    AssistantApprovalSummary(
        MatrixApprovalRequest(
            id = "preview",
            kind = "exec",
            title = "Check available storage",
            description = null,
            commandText = "df -h",
            agentId = null,
            target = "Build-PC",
            expiresAtMillis = 1L,
            allowedDecisions = listOf(ApprovalDecision.AllowOnce, ApprovalDecision.Deny),
        ),
        originalBody = null,
    )
}

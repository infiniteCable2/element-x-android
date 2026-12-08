/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.element.android.features.assistant.api.ApprovalKind
import io.element.android.features.assistant.api.ApprovalRef
import io.element.android.features.assistant.api.ApprovalReview
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.matrix.api.timeline.item.event.MatrixAssistantNotice

@Composable
fun RememberAssistantResult(target: OperatorTarget, result: MatrixAssistantNotice.Result) {
    val context = LocalContext.current
    LaunchedEffect(target, result) {
        val kind = ApprovalKind.entries.single { it.wireValue == result.kind }
        context.bindings<AssistantConsoleBindings>().assistantInbox().observeResult(
            AssistantInbox.ResultHint(target, ApprovalRef(result.id, kind), result.originalEventId)
        )
    }
}

/** A Matrix hint cannot supply decision buttons. Bind the expanded card to a fresh personal Gateway review. */
@Composable
fun AssistantChatReview(
    target: OperatorTarget,
    ref: ApprovalRef,
    title: String,
    originalEventId: String?,
    expiresAt: Long,
    summary: @Composable (() -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val services = remember(context) { context.bindings<AssistantConsoleBindings>() }
    val inbox by services.assistantInbox().state.collectAsState()
    val terminal = inbox.takeIf { it.target == target }?.closed?.get(ref)
    if (terminal != null) {
        Text(title)
        ApprovalPanel(terminal, false) { _, _ -> }
        return
    }
    var expanded by remember(target, ref) { mutableStateOf(false) }
    val hints by services.assistantInbox().resultHints.collectAsState()
    val linked = hints.any { it.target == target && it.ref == ref && it.eventId == originalEventId }
    val currentRequest = expiresAt > System.currentTimeMillis()
    if (!expanded && !linked && !currentRequest) {
        summary { expanded = true }
        return
    }
    val scope = rememberCoroutineScope()
    val model = remember(target, ref, services, scope) {
        AssistantConsoleModel(services.assistantOperator(), services.assistantInbox(), target.account, target, ConsolePage.Approval(ref), scope)
    }
    LaunchedEffect(model) { model.show() }
    val content by model.content.collectAsState()
    when (val state = content) {
        ConsoleContent.Loading -> CircularProgressIndicator()
        is ConsoleContent.Approval -> {
            if (state.review is ApprovalReview.Closed) Text(title)
            ApprovalPanel(state.review, state.canDecide, model::decide)
        }
        is ConsoleContent.Pair -> summary { AssistantConsoleNavigation.review(context, target, ref) }
        else -> summary { AssistantConsoleNavigation.review(context, target, ref) }
    }
}

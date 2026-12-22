/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.AgentQuestion
import io.element.android.features.assistant.api.ApprovalReview
import io.element.android.features.assistant.api.GatewayDevice
import io.element.android.features.assistant.api.PairingOwner
import io.element.android.libraries.matrix.api.timeline.item.event.ApprovalDecision
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.text.DateFormat
import java.util.Date

@Composable
private fun expiry(deadline: Long): Boolean {
    var expired by remember(deadline) { mutableStateOf(System.currentTimeMillis() >= deadline) }
    LaunchedEffect(deadline) {
        delay((deadline - System.currentTimeMillis()).coerceAtLeast(0))
        expired = true
    }
    val time = remember(deadline) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(deadline)) }
    Text(
        if (expired) stringResource(R.string.screen_assistant_expired) else stringResource(R.string.screen_assistant_until, time),
        color = ElementTheme.colors.textSecondary,
    )
    return expired
}

@Composable
internal fun ApprovalPanel(review: ApprovalReview, canDecide: Boolean, decide: (ApprovalReview.Pending, ApprovalDecision) -> Unit) {
    if (review is ApprovalReview.Closed) {
        SectionTitle(
            when (review.status) {
            ApprovalReview.Status.Allowed -> when (review.decision) {
                ApprovalDecision.AllowOnce -> R.string.screen_assistant_allowed_once
                ApprovalDecision.AllowAlways -> R.string.screen_assistant_allowed_always
                else -> R.string.screen_assistant_allowed
            }
            ApprovalReview.Status.Denied -> R.string.screen_assistant_denied
            ApprovalReview.Status.Expired -> R.string.screen_assistant_expired
            ApprovalReview.Status.Cancelled -> R.string.screen_assistant_cancelled
        }
        )
        review.resolver?.let { Text(stringResource(R.string.screen_assistant_resolver, it)) }
        return
    }
    val request = review as ApprovalReview.Pending
    Text(request.title ?: stringResource(R.string.screen_assistant_tool), style = ElementTheme.typography.fontBodyLgMedium)
    listOfNotNull(request.actor, request.agentId, request.target, request.plugin, request.tool, request.severity, request.description, request.detail)
        .distinct().forEach { Text(it) }
    request.proposalHash?.let { SelectionContainer { Text(it, fontFamily = FontFamily.Monospace) } }
    request.command?.let { command ->
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = ElementTheme.colors.bgSubtleSecondary,
            modifier = Modifier.fillMaxWidth(),
        ) { SelectionContainer { Text(command, modifier = Modifier.padding(12.dp), fontFamily = FontFamily.Monospace) } }
    }
    request.warning?.let {
        SectionTitle(R.string.screen_assistant_notice)
        Text(it)
    }
    request.scope?.let {
        SectionTitle(R.string.screen_assistant_scope)
        ScopeDetails(it)
    }
    request.streamProposal?.let {
        SectionTitle(R.string.screen_assistant_details)
        ScopeDetails(it)
    }
    request.externalLabel?.let { Text(it) }
    val expired = expiry(request.expiresAtMillis)
    var confirmAlways by remember(request) { mutableStateOf(false) }
    for (choice in request.options) {
        if (!request.canDecide || !canDecide || choice in request.externallyResolved) continue
        val label = when (choice) {
            ApprovalDecision.Deny -> R.string.screen_assistant_deny
            ApprovalDecision.AllowOnce -> R.string.screen_assistant_allow
            ApprovalDecision.AllowAlways -> R.string.screen_assistant_always
        }
        OutlinedButton(
            onClick = { if (choice == ApprovalDecision.AllowAlways) confirmAlways = true else decide(request, choice) },
            enabled = !expired,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(label)) }
    }
    if (confirmAlways && !expired) {
        Confirmation(R.string.screen_assistant_always, {
            Text(request.title ?: stringResource(R.string.screen_assistant_tool))
            request.command?.let { Text(it, fontFamily = FontFamily.Monospace) }
            request.scope?.let { ScopeDetails(it) }
        }, { confirmAlways = false }, {
            confirmAlways = false
            decide(request, ApprovalDecision.AllowAlways)
        })
    }
}

@Composable
private fun ScopeDetails(scope: JsonObject) {
    for ((field, value) in scope) {
        val text = when (value) {
            is JsonPrimitive -> value.content
            is JsonArray -> value.joinToString { if (it is JsonPrimitive) it.content else it.toString() }
            else -> value.toString()
        }
        Text("$field · $text")
    }
}

@Composable
internal fun QuestionPanel(question: AgentQuestion, canAnswer: Boolean, submit: (AgentQuestion, Map<String, List<String>>) -> Unit) {
    if (question.status != AgentQuestion.Status.Pending) {
        SectionTitle(
            when (question.status) {
            AgentQuestion.Status.Answered -> R.string.screen_assistant_answered
            AgentQuestion.Status.Cancelled -> R.string.screen_assistant_cancelled
            else -> R.string.screen_assistant_expired
        }
        )
        return
    }
    question.message?.let { Text(it, style = ElementTheme.typography.fontBodyLgMedium) }
    val selected = remember(question) { mutableStateMapOf<String, List<String>>() }
    val typed = remember(question) { mutableStateMapOf<String, String>() }
    val answers = mutableMapOf<String, List<String>>()
    for (field in question.fields) {
        field.header?.takeIf(String::isNotBlank)?.let { Text(it, color = ElementTheme.colors.textSecondary) }
        Text(field.prompt)
        if (field.requiresDashboard) Text(stringResource(R.string.screen_assistant_unavailable_choice))
        val values = selected[field.id].orEmpty()
        for (option in field.options) {
            FilterChip(
                selected = option.value in values,
                onClick = {
                    selected[field.id] = when {
                        option.value in values -> values - option.value
                        field.multiple -> values + option.value
                        else -> listOf(option.value)
                    }
                    if (!field.multiple) typed.remove(field.id)
                },
                enabled = canAnswer && !field.requiresDashboard,
                label = {
                    Column {
                    Text(option.label)
                    option.description?.let { Text(it, style = ElementTheme.typography.fontBodySmRegular) }
                }
                },
            )
        }
        val text = typed[field.id].orEmpty()
        if (field.allowText && !field.requiresDashboard) {
            OutlinedTextField(
                value = text,
                onValueChange = {
                    typed[field.id] = it
                    if (!field.multiple && it.isNotEmpty()) selected.remove(field.id)
                },
                label = { Text(stringResource(R.string.screen_assistant_other)) },
                keyboardOptions = if (field.secret) {
                    KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
                } else {
                    KeyboardOptions.Default
                },
                visualTransformation = if (field.secret) PasswordVisualTransformation() else VisualTransformation.None,
                enabled = canAnswer,
            )
        }
        answers[field.id] = values + when {
            text.isEmpty() -> emptyList()
            field.lines -> text.lines()
            else -> listOf(text)
        }
    }
    val expired = expiry(question.expiresAtMillis)
    Button(
        onClick = {
            val saved = answers.toMap()
            typed.clear()
            selected.clear()
            submit(question, saved)
        },
        enabled = canAnswer && !expired && question.fields.all { !it.requiresDashboard && (it.allowEmpty || answers[it.id].orEmpty().isNotEmpty()) },
    ) { Text(stringResource(R.string.screen_assistant_submit)) }
}

@Composable
internal fun DevicePanel(
    content: ConsoleContent.Device,
    change: (GatewayDevice, DeviceOperation, String) -> Unit,
    status: @Composable () -> Unit,
) {
    val device = content.device
    var operation by remember(device) { mutableStateOf<DeviceOperation?>(null) }
    var name by remember(device) { mutableStateOf(device.name) }
    Text(device.name, style = ElementTheme.typography.fontBodyLgMedium)
    SelectionContainer { Text(device.id, fontFamily = FontFamily.Monospace) }
    if (device.requestId == null && (device.owner == PairingOwner.Node || "node" in device.roles)) {
        status()
        Text(stringResource(R.string.screen_node_restricted), style = ElementTheme.typography.fontBodySmRegular)
        if (device.permissions.isNotEmpty() || device.roles.isNotEmpty()) {
            SectionTitle(R.string.screen_node_listed)
            Text(stringResource(R.string.screen_node_listed_help), style = ElementTheme.typography.fontBodySmRegular)
        }
    }
    if (device.roles.isNotEmpty()) Text(device.roles.joinToString())
    if (device.requestId != null) {
        content.previous?.let { prior ->
            SectionTitle(R.string.screen_assistant_previous)
            Text((prior.roles + prior.permissions).joinToString().ifEmpty { "—" })
        }
        SectionTitle(R.string.screen_assistant_access)
    }
    device.permissions.forEach { Text(it) }
    if (device.devicePermissions.isNotEmpty()) {
        SectionTitle(R.string.screen_assistant_android_rights)
        for ((permission, granted) in device.devicePermissions) {
            Text(stringResource(if (granted) R.string.screen_assistant_permission_granted else R.string.screen_assistant_permission_missing, permission))
        }
    }
    val actions = if (device.requestId != null) {
        listOf(DeviceOperation.Approve, DeviceOperation.Reject)
    } else {
        buildList {
            if (device.id == content.operatorId) {
                add(DeviceOperation.Rename)
                if (device.owner == PairingOwner.Device && "node" in device.roles) add(DeviceOperation.RevokeNode)
                add(DeviceOperation.Remove)
            }
        }
    }
    for (action in actions) {
        val method = when (action) {
            DeviceOperation.RevokeNode -> "device.token.revoke"
            DeviceOperation.Rename -> if (device.owner == PairingOwner.Node) "node.rename" else "device.pair.rename"
            else -> "${device.owner.prefix}.${action.name.lowercase()}"
        }
        if (method in content.methods) OutlinedButton(onClick = { operation = action }) { Text(stringResource(action.label(device.owner))) }
    }
    operation?.let { action ->
        Confirmation(action.label(device.owner), {
            Text(device.name)
            Text(device.id, fontFamily = FontFamily.Monospace)
            if (action == DeviceOperation.Rename) OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.screen_assistant_name)) })
            if (action == DeviceOperation.Approve) Text((device.roles + device.permissions).joinToString())
            if (action == DeviceOperation.Remove || action == DeviceOperation.RevokeNode) {
                Text(stringResource(if (action == DeviceOperation.Remove &&
                    device.owner == PairingOwner.Device) {
                        R.string.screen_assistant_unpair_effect
                    } else {
                        R.string.screen_assistant_revoke_effect
                    }))
            }
        }, { operation = null }, {
            operation = null
            change(device, action, name)
        })
    }
}

@StringRes
private fun DeviceOperation.label(owner: PairingOwner): Int = when (this) {
    DeviceOperation.Approve -> R.string.screen_assistant_pair_allow
    DeviceOperation.Reject -> R.string.screen_assistant_deny
    DeviceOperation.Rename -> R.string.screen_assistant_rename
    DeviceOperation.RevokeNode -> R.string.screen_assistant_remove_node
    DeviceOperation.Remove -> if (owner == PairingOwner.Node) R.string.screen_assistant_remove_node else R.string.screen_assistant_remove_device
}

@Composable
private fun Confirmation(@StringRes title: Int, body: @Composable () -> Unit, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(title)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { body() } },
        confirmButton = { Button(onClick = confirm) { Text(stringResource(R.string.screen_assistant_confirm)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.screen_assistant_back)) } },
    )
}

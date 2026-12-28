/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.GatewayDevice
import io.element.android.features.assistant.api.GatewayReport
import io.element.android.libraries.architecture.bindings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import java.text.DateFormat
import java.util.Date

@Composable
internal fun AssistantConsoleScreen(page: ConsolePage, content: ConsoleContent, model: AssistantConsoleModel, back: () -> Unit) {
    val history = remember(model, page) { InventorySessions() }
    if (content is ConsoleContent.Stock && page is ConsolePage.Inventory) {
        val nav = remember(content) { history.navigation(content.owner, page.sites) }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        var interrupted by remember(content, lifecycle) { mutableStateOf(lifecycle.currentState != Lifecycle.State.RESUMED) }
        fun browsing() = nav.page !is DevicePage.Setup && nav.page != DevicePage.GoogleTv
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { interrupted = true }
        LaunchedEffect(model, content, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                // Leave setup and local discovery alone. Check again on return.
                snapshotFlow { browsing() }.collectLatest { visible ->
                    if (visible) {
                        if (!interrupted) delay(GATEWAY_SNAPSHOT_MS)
                        model.refreshVisibleInventory(content, ::browsing)
                    } else {
                        interrupted = true
                    }
                }
            }
        }
        if (interrupted && browsing()) {
            CircularProgressIndicator()
            return
        }
        if (nav.page is DevicePage.Setup && NODE_SETUP in content.methods) {
            NodeSetupScreen(model, content.owner, content.methods) { issued ->
                if (issued != null) {
                    nav.afterSetup()
                    model.afterSetup(content, issued)
                } else {
                    nav.back()
                }
            }
        } else {
            InventoryView(
                content.inventory, nav, NODE_SETUP in content.methods, content.notice,
                back = back,
                refresh = { if (model.content.value === content) model.show() },
                update = { model.updateInventory(content, it) },
                match = content.match,
                requestAccess = if (content.canUpgrade) ({ model.requestPairingAccess(content) }) else null,
                personalOnly = content.owner.pairingScope == MatrixOperatorConnection.PERSONAL_PAIRING,
                recheck = (content.link as? InventoryLink.Pending)?.let {
                    val resume = if (content.canResumeReview) ({ model.recheckInventoryLink(content, resumeReview = true) }) else null
                    InventoryRecheck(it.state, resume) { model.recheckInventoryLink(content) }
                },
            )
        }
        return
    }
    var setup by remember(content) { mutableStateOf(false) }
    if (setup && content is ConsoleContent.Devices && content.offer != null) {
        NodeSetupScreen(model, content.offer, content.methods) { issued ->
            setup = false
            if (issued != null) model.afterSetup(content, issued)
        }
        return
    }
    Surface(color = ElementTheme.colors.bgCanvasDefault, modifier = Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = back) { Text(stringResource(R.string.screen_assistant_back)) }
                if (content !is ConsoleContent.Pair && content !is ConsoleContent.Loading && content !is ConsoleContent.WaitingForOwner) {
                    TextButton(onClick = { if (model.content.value === content) model.show() }) {
                        Text(stringResource(R.string.screen_assistant_refresh))
                    }
                }
            }
            Text(
                stringResource(
                    when (page) {
                    ConsolePage.Inbox -> R.string.screen_assistant_inbox
                    is ConsolePage.Inventory -> if (page.sites) R.string.screen_inventory_places else R.string.screen_inventory_title
                    is ConsolePage.PairRequest -> R.string.screen_assistant_pairings
                    ConsolePage.Devices, is ConsolePage.Device -> R.string.screen_assistant_devices
                    is ConsolePage.History -> R.string.screen_assistant_history
                    is ConsolePage.Approval -> R.string.screen_assistant_review
                    is ConsolePage.Report -> page.report.label()
                    is ConsolePage.Question -> R.string.screen_assistant_questions
                }
                ),
                style = ElementTheme.typography.fontHeadingLgBold,
            )
            if (content is ConsoleContent.Inbox || content is ConsoleContent.History || content is ConsoleContent.Devices) {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    NavButton(R.string.screen_assistant_inbox) { model.show(ConsolePage.Inbox) }
                    NavButton(R.string.screen_assistant_history) { model.show(ConsolePage.History()) }
                    NavButton(R.string.screen_assistant_devices) { model.show(ConsolePage.Devices) }
                }
            }
            if (content is ConsoleContent.Inbox) {
                val context = LocalContext.current
                if (managementEntryVisible(model.account, requireLocalKey = true)) {
                    TextButton(onClick = { AssistantConsoleNavigation.management(context, model.account) }) {
                        Text(stringResource(R.string.screen_management_requests))
                    }
                }
            }
            if (content is ConsoleContent.Approval || content is ConsoleContent.Question) {
                val context = LocalContext.current
                TextButton(onClick = {
                    model.openConversation { target -> context.bindings<AssistantConsoleBindings>().conversationOpener().open(context, target) }
                }) { Text(stringResource(R.string.screen_assistant_original)) }
            }
            key(page, content) {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (content) {
                        is ConsoleContent.InventoryInterrupted, ConsoleContent.InventoryUnavailable -> Text(stringResource(R.string.screen_inventory_error))
                        is ConsoleContent.Stock, ConsoleContent.Loading -> CircularProgressIndicator()
                        ConsoleContent.WaitingForOwner -> Text(stringResource(R.string.screen_assistant_wait_owner))
                        ConsoleContent.UpgradeRejected -> Text(stringResource(R.string.screen_assistant_upgrade_rejected))
                        ConsoleContent.UpgradeUnconfirmed -> {
                            Text(stringResource(R.string.screen_assistant_upgrade_unknown))
                            NavButton(R.string.screen_assistant_recover_pairing) { model.showPairing(recovery = true) }
                        }
                        ConsoleContent.MissingTarget -> Text(stringResource(R.string.screen_assistant_setup_target))
                        ConsoleContent.SignInDenied -> Text(stringResource(R.string.screen_assistant_sign_in_denied))
                        ConsoleContent.Unavailable -> {
                            Text(stringResource(R.string.screen_assistant_unavailable))
                            NavButton(R.string.screen_assistant_pair_again) { model.showPairing() }
                            NavButton(R.string.screen_assistant_recover_pairing) { model.showPairing(recovery = true) }
                        }
                        ConsoleContent.ReportExpired -> Text(stringResource(R.string.screen_assistant_report_expired))
                        is ConsoleContent.Report -> {
                            val data = content.data
                            data.version?.let { Text(stringResource(R.string.screen_assistant_version, it)) }
                            Text(
                                stringResource(R.string.screen_assistant_updated, DateFormat.getDateTimeInstance().format(Date(data.updatedAt))),
                                style = ElementTheme.typography.fontBodySmRegular
                            )
                            if (data.rows.isEmpty()) Text(stringResource(R.string.screen_assistant_no_entries))
                            data.rows.forEach { row ->
                                Text(row.name, style = ElementTheme.typography.fontBodyLgMedium)
                                row.detail?.takeIf(String::isNotBlank)?.let { Text(it) }
                                row.available?.let { Text(stringResource(if (it) R.string.screen_assistant_available else R.string.screen_assistant_inactive)) }
                                HorizontalDivider()
                            }
                            if (data.hasMore) Text(stringResource(R.string.screen_assistant_more_dashboard))
                        }
                        is ConsoleContent.Pair -> PairOperator(content, model::pair, model::continuePairing, model::cancelPairing)
                        is ConsoleContent.Inbox -> {
                            if (content.items.count == 0) Text(stringResource(R.string.screen_assistant_empty))
                            for (approval in content.items.approvals) {
                                val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(approval.expiresAtMillis))
                                ConsoleRow(
                                    approval.title ?: approval.command ?: stringResource(R.string.screen_assistant_tool),
                                    listOfNotNull(approval.agentId, approval.target, stringResource(R.string.screen_assistant_until, time)).joinToString(" · ")
                                ) {
                                    model.show(ConsolePage.Approval(approval.ref))
                                }
                            }
                            for (question in content.items.questions) {
                                ConsoleRow(
                                    question.message ?: question.fields.first().prompt,
                                    question.agentId
                                ) { model.show(ConsolePage.Question(question.id)) }
                            }
                            for (device in content.items.pairings) {
                                ConsoleRow(device.name, stringResource(R.string.screen_assistant_pairings)) { model.show(ConsolePage.Device(device)) }
                            }
                        }
                        is ConsoleContent.Approval -> ApprovalPanel(content.review, content.canDecide, model::decide)
                        is ConsoleContent.Question -> QuestionPanel(content.question, content.canAnswer, model::answer)
                        is ConsoleContent.Devices -> {
                            if (content.offer != null) {
                                Button(onClick = { setup = true }, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.screen_node_title))
                                }
                            }
                            content.recent?.let { reference ->
                                SectionTitle(R.string.screen_node_recent)
                                Text(reference.id.chunked(8).joinToString(" "), style = ElementTheme.typography.fontBodySmRegular)
                                NodeStatusPanel(model, reference)
                            }
                            if (content.devices.nodes.isNotEmpty()) {
                                Text(stringResource(R.string.screen_node_existing), style = ElementTheme.typography.fontBodySmRegular)
                            }
                            if (content.canUpgrade) {
                                val personal = content.owner?.pairingScope == MatrixOperatorConnection.PERSONAL_PAIRING
                                TextButton(onClick = { model.requestPairingAccess(content) }) {
                                    Text(stringResource(if (personal) R.string.request_personal_pairing else R.string.screen_assistant_upgrade))
                                }
                            }
                            DeviceSection(R.string.screen_assistant_pairings, content.devices.pending, model)
                            DeviceSection(R.string.screen_assistant_nodes, content.devices.nodes, model)
                            DeviceSection(R.string.screen_assistant_paired, content.devices.paired, model)
                            GatewayReport.entries.filter { it.method in content.methods }.forEach { report ->
                                ConsoleRow(stringResource(report.label()), null) { model.show(ConsolePage.Report(report)) }
                            }
                        }
                        is ConsoleContent.Device -> {
                            DevicePanel(content, model::changeDevice) {
                                content.reference?.let { NodeStatusPanel(model, it) } ?: Text(stringResource(R.string.screen_node_unknown))
                            }
                        }
                        is ConsoleContent.History -> {
                            if (content.entries.isEmpty()) Text(stringResource(R.string.screen_assistant_no_entries))
                            for ((title, ref) in content.entries) ConsoleRow(title, ref.kind.wireValue) { model.show(ConsolePage.Approval(ref)) }
                            content.nextCursor?.let { cursor ->
                                TextButton(onClick = { model.show(ConsolePage.History(cursor)) }) { Text(stringResource(R.string.screen_assistant_older)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PairOperator(pair: ConsoleContent.Pair, onPair: (String) -> Unit, onContinue: () -> Unit, onCancel: () -> Unit) {
    var code by remember { mutableStateOf("") }
    Text(stringResource(if (pair.recovery) R.string.screen_assistant_recovery_setup else R.string.screen_assistant_setup))
    SectionTitle(R.string.screen_assistant_fingerprint)
    SelectionContainer { Text(pair.identity.fingerprint) }
    SectionTitle(R.string.screen_assistant_public_key)
    SelectionContainer { Text(pair.identity.publicKey) }
    if (pair.step == PairingStep.Waiting || pair.step == PairingStep.Unconfirmed) {
        Text(stringResource(if (pair.step == PairingStep.Waiting) R.string.screen_assistant_pair_pending else R.string.screen_assistant_pair_unknown))
        Button(onClick = onContinue) { Text(stringResource(R.string.screen_assistant_pair_continue)) }
        TextButton(onClick = onCancel) { Text(stringResource(R.string.screen_assistant_pair_cancel)) }
        return
    }
    if (pair.step == PairingStep.NewCode) Text(stringResource(R.string.screen_assistant_pair_new_code))
    OutlinedTextField(
        value = code,
        onValueChange = { code = it },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        label = { Text(stringResource(R.string.screen_assistant_code)) },
        visualTransformation = PasswordVisualTransformation(),
    )
    Button(onClick = {
        val token = code.trim()
        code = ""
        onPair(token)
    }, enabled = code.isNotBlank()) {
        Text(stringResource(R.string.screen_assistant_pair))
    }
}

@Composable
internal fun SectionTitle(@StringRes id: Int) = Text(stringResource(id), style = ElementTheme.typography.fontBodyLgMedium)

@Composable
private fun NavButton(@StringRes title: Int, click: () -> Unit) = TextButton(onClick = click) { Text(stringResource(title)) }

@Composable
internal fun ConsoleRow(title: String, subtitle: String?, onClick: () -> Unit) {
    Surface(onClick = onClick, color = ElementTheme.colors.bgCanvasDefault, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = ElementTheme.typography.fontBodyLgMedium)
            if (!subtitle.isNullOrBlank()) Text(subtitle, color = ElementTheme.colors.textSecondary, maxLines = 2)
        }
    }
    HorizontalDivider()
}

@StringRes
private fun GatewayReport.label() = when (this) {
    GatewayReport.Scheduler -> R.string.screen_assistant_scheduler
    GatewayReport.Health -> R.string.screen_assistant_health
    GatewayReport.Agents -> R.string.screen_assistant_agents
    GatewayReport.Models -> R.string.screen_assistant_models
    GatewayReport.Skills -> R.string.screen_assistant_skills
    GatewayReport.Channels -> R.string.screen_assistant_channels
    GatewayReport.Automations -> R.string.screen_assistant_automations
}

@Composable
private fun DeviceSection(@StringRes title: Int, devices: List<GatewayDevice>, model: AssistantConsoleModel) {
    if (devices.isEmpty()) return
    SectionTitle(title)
    devices.forEach {
        ConsoleRow(it.name, stringResource(
            when {
            it.requestId != null -> R.string.screen_assistant_pairings
            it.connected -> R.string.screen_assistant_online
            it.wakeable == true -> R.string.screen_assistant_wake
            else -> R.string.screen_assistant_offline
        }
        )) { model.show(ConsolePage.Device(it)) }
    }
}

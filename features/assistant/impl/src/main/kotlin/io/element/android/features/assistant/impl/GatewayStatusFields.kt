/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import io.element.android.compound.theme.ElementTheme
import java.text.DateFormat
import java.util.Date

@Composable
internal fun GatewayStatusFields(status: GatewayStatus) {
    val unknown = stringResource(R.string.gateway_status_unavailable)
    val ready = stringResource(R.string.gateway_status_ready)
    val unavailable = stringResource(R.string.gateway_status_not_ready)
    val degraded = stringResource(R.string.gateway_status_degraded)
    val normal = stringResource(R.string.gateway_status_normal)
    HorizontalDivider()
    Text(stringResource(R.string.gateway_status_sample, DateFormat.getDateTimeInstance().format(Date(status.sampledAtMs))))
    val check = status.readiness
    if (check == null) {
        ManagementField(R.string.gateway_status_ready_group, unknown)
    } else {
        ManagementField(R.string.gateway_status_core, if (check.coreReady) ready else unavailable)
        ManagementField(R.string.gateway_status_overall, if (check.ready) ready else unavailable)
        Text(stringResource(R.string.gateway_status_problems, check.failing, check.degraded, check.suppressed))
        if (check.stateDatabaseFailure) Text(stringResource(R.string.gateway_status_db_error))
        if (check.agentDatabaseRefusals > 0) Text(stringResource(R.string.gateway_status_agent_db, check.agentDatabaseRefusals))
        val minutes = check.uptimeMs / 60_000
        ManagementField(R.string.gateway_status_uptime, stringResource(R.string.gateway_status_duration, minutes / 60, minutes % 60))
    }
    HorizontalDivider()
    Text(stringResource(R.string.gateway_status_runtime), style = ElementTheme.typography.fontBodyMdMedium)
    ManagementField(
        R.string.gateway_status_model,
        status.model?.let { stringResource(R.string.gateway_status_pending, if (it.degraded) degraded else normal, it.pendingAgents) } ?: unknown,
    )
    ManagementField(
        R.string.gateway_status_loop,
        status.eventLoop?.let { stringResource(R.string.gateway_status_delay, if (it.degraded) degraded else normal, it.delayP99Ms) } ?: unknown,
    )
    ManagementField(
        R.string.gateway_status_memory,
        status.rssBytes?.let { stringResource(R.string.gateway_status_mib, it / 1_048_576) } ?: unknown,
    )
    ManagementField(R.string.gateway_status_crashes, status.recentCrashes.toString())
    ManagementField(
        R.string.gateway_status_config,
        when (status.configState) {
            GatewayStatus.ConfigState.Settled -> stringResource(R.string.gateway_status_settled)
            GatewayStatus.ConfigState.Unsettled -> stringResource(R.string.gateway_status_unsettled)
            GatewayStatus.ConfigState.RestartPending -> stringResource(R.string.gateway_status_restart)
            null -> unknown
        },
    )
    if (status.configState == GatewayStatus.ConfigState.Unsettled || status.configState == GatewayStatus.ConfigState.RestartPending) {
        Text(stringResource(R.string.gateway_status_review))
    }
    ManagementField(
        R.string.gateway_status_reload,
        when (status.hotReload) {
            true -> stringResource(R.string.gateway_status_active)
            false -> stringResource(R.string.gateway_status_disabled)
            null -> unknown
        },
    )
    status.dashboard?.let { url ->
        Text(stringResource(R.string.screen_assistant_dashboard_scope), style = ElementTheme.typography.fontBodySmRegular)
        val uriHandler = LocalUriHandler.current
        TextButton(onClick = { uriHandler.openUri(url) }) { Text(stringResource(R.string.screen_assistant_dashboard)) }
    }
}

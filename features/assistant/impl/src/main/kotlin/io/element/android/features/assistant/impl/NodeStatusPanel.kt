// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.TextButton
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun NodeStatusPanel(model: AssistantConsoleModel, reference: NodeReference) {
    key(model, reference) {
        ForegroundNodeStatus { model.status(reference) }
    }
}

@Composable
internal fun ForegroundNodeStatus(read: suspend () -> NodeStatus) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var refresh by remember { mutableIntStateOf(0) }
    var state by remember(lifecycle, refresh) { mutableStateOf<NodeStatus>(NodeStatus.Checking) }
    LaunchedEffect(lifecycle, refresh) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                while (true) {
                    state = NodeStatus.Checking
                    val result = withTimeoutOrNull(25_000L) { read() } ?: NodeStatus.Unknown
                    ensureActive()
                    state = result
                    // A missing proof ends the automatic checks. Only the user can retry.
                    if (result !is NodeStatus.Verified) awaitCancellation()
                    delay(30_000L)
                }
            } finally {
                state = NodeStatus.Checking
            }
        }
    }
    StatusCard(state) { refresh++ }
}

@Composable
internal fun StatusCard(state: NodeStatus, refresh: () -> Unit) {
    val colors = ElementTheme.colors
    val fonts = ElementTheme.typography
    Surface(color = colors.bgSubtlePrimary, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.screen_node_status), Modifier.semantics { heading() }, style = fonts.fontBodyLgMedium)
            when (state) {
                NodeStatus.Checking -> Text(stringResource(R.string.screen_node_checking))
                NodeStatus.Unknown -> Text(stringResource(R.string.screen_node_unknown))
                is NodeStatus.Verified -> {
                    StatusLine(R.string.screen_node_paired, state.paired)
                    HorizontalDivider()
                    StatusLine(R.string.screen_node_connected, state.connected)
                    HorizontalDivider()
                    StatusLine(R.string.screen_node_assigned, state.assigned)
                    HorizontalDivider()
                    StatusLine(R.string.screen_node_voice, state.voice)
                    Text(
                        stringResource(
                            when {
                                !state.paired && state.assigned -> R.string.screen_node_assigned_unpaired
                                !state.paired -> R.string.screen_node_no_pair
                                !state.connected -> R.string.screen_node_no_connection
                                !state.assigned -> R.string.screen_node_no_profile
                                else -> R.string.screen_node_limits
                            }
                        ),
                        color = colors.textSecondary, style = fonts.fontBodySmRegular,
                    )
                }
            }
            if (state != NodeStatus.Checking) {
                TextButton(stringResource(R.string.screen_node_refresh), refresh)
            }
        }
    }
}

@Composable
private fun StatusLine(@StringRes label: Int, enabled: Boolean) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), Modifier.weight(1f), style = ElementTheme.typography.fontBodyMdRegular)
        Text(
            stringResource(if (enabled) R.string.screen_node_yes else R.string.screen_node_no),
            color = if (enabled) ElementTheme.colors.textActionAccent else ElementTheme.colors.textSecondary,
            style = ElementTheme.typography.fontBodyMdMedium,
        )
    }
}

internal class StatusPreviews : PreviewParameterProvider<NodeStatus> {
    override val values = sequenceOf(
        NodeStatus.Checking, NodeStatus.Unknown, NodeStatus.Verified(false, false, false, false),
        NodeStatus.Verified(true, false, true, false), NodeStatus.Verified(true, true, false, false),
        NodeStatus.Verified(true, true, true, false), NodeStatus.Verified(true, true, true, true),
        NodeStatus.Verified(false, false, true, false),
    )
}

@PreviewsDayNight
@Composable
internal fun StatusPreview(@PreviewParameter(StatusPreviews::class) state: NodeStatus) = ElementPreview {
    StatusCard(state) {}
}

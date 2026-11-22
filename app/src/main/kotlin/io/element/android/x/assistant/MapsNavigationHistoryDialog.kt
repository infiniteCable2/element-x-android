/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import io.element.android.features.androidtoolbox.impl.MapsNavigationHistoryEntry
import io.element.android.features.androidtoolbox.impl.MapsNavigationProgress
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.designsystem.theme.components.TextButton
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.x.R
import java.text.DateFormat
import java.util.Date

@Composable
internal fun MapsNavigationHistoryDialog(entries: List<MapsNavigationHistoryEntry>, onDismiss: () -> Unit) {
    val timestamps = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.screen_assistant_settings_maps_history)) },
        text = {
            if (entries.isEmpty()) {
                Text(stringResource(R.string.screen_assistant_settings_maps_history_empty))
            } else {
                LazyColumn(Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(entries.asReversed()) { entry ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            HorizontalDivider()
                            Text(stringResource(R.string.screen_assistant_settings_maps_history_observed, timestamps.format(Date(entry.observedAtMs))))
                            Text(stringResource(R.string.screen_assistant_settings_maps_history_posted, timestamps.format(Date(entry.notificationPostedAtMs))))
                            entry.instruction?.let { Text(it) }
                            entry.arrivalTime?.let { Text(stringResource(R.string.screen_assistant_settings_maps_history_arrival, it)) }
                            val actionType = entry.actionType?.toString() ?: stringResource(R.string.screen_assistant_settings_maps_history_missing)
                            Text(stringResource(R.string.screen_assistant_settings_maps_history_action, actionType))
                            entry.progress?.let { MapsNavigationHistoryProgress(it) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(text = stringResource(CommonStrings.action_close), onClick = onDismiss) },
    )
}

@Composable
private fun MapsNavigationHistoryProgress(progress: MapsNavigationProgress) {
    val value = progress.progressMeters
    val max = progress.maxMeters
    when {
        value != null && max != null -> Text(stringResource(R.string.screen_assistant_settings_maps_history_progress_range, value, max))
        value != null -> Text(stringResource(R.string.screen_assistant_settings_maps_history_progress_value, value))
        max != null -> Text(stringResource(R.string.screen_assistant_settings_maps_history_progress_max, max))
    }
    progress.indeterminate?.let { indeterminate ->
        Text(
            stringResource(
                if (indeterminate) R.string.screen_assistant_settings_maps_history_progress_indeterminate
                else R.string.screen_assistant_settings_maps_history_progress_determinate,
            ),
        )
    }
    progress.segmentLengthsMeters?.let { lengths ->
        Text(stringResource(R.string.screen_assistant_settings_maps_history_progress_segments, lengths.joinToString(", ")))
    }
}

private class MapsNavigationHistoryPreviewProvider : PreviewParameterProvider<List<MapsNavigationHistoryEntry>> {
    override val values = sequenceOf(
        emptyList(),
        listOf(
            MapsNavigationHistoryEntry("Bear right", "15:40", null, 1_767_624_215_000, 1_767_624_200_000),
            MapsNavigationHistoryEntry(
                "At the roundabout, take the second exit", "15:41", 42, 1_767_624_300_000, 1_767_624_299_000,
                MapsNavigationProgress(progressMeters = 2, maxMeters = 351, indeterminate = false, segmentLengthsMeters = listOf(2, 349)),
            ),
        ),
    )
}

@PreviewsDayNight
@Composable
private fun MapsNavigationHistoryPreview(@PreviewParameter(MapsNavigationHistoryPreviewProvider::class) entries: List<MapsNavigationHistoryEntry>) {
    ElementPreview { MapsNavigationHistoryDialog(entries, onDismiss = {}) }
}

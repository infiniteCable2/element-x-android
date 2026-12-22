// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Button
import io.element.android.libraries.designsystem.theme.components.OutlinedButton
import io.element.android.libraries.designsystem.theme.components.TextButton

@Composable
internal fun NearbyPanel(search: SearchState, select: (String) -> Unit, retry: () -> Unit, alternatives: () -> Unit) {
    val wide = Modifier.fillMaxWidth()
    val message = when (search) {
        SearchState.Finished -> R.string.screen_node_search_finished
        SearchState.Unavailable -> R.string.screen_node_search_unavailable
        is SearchState.Searching -> if (search.addresses.isEmpty()) R.string.screen_node_searching else R.string.screen_node_pick
    }
    Text(
        stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = ElementTheme.typography.fontBodyMdMedium,
    )
    if (search is SearchState.Searching) {
        if (search.addresses.isEmpty()) CircularProgressIndicator()
        for (address in search.addresses) {
            OutlinedButton(address, { select(address) }, wide)
        }
    } else {
        Button(stringResource(R.string.screen_node_search_again), retry, wide)
    }
    TextButton(stringResource(R.string.screen_node_other), alternatives, wide)
}

private enum class NetworkGuide(val label: Int, val hint: Int) {
    Comma(R.string.screen_node_car, R.string.screen_node_car_hint),
    Show(R.string.screen_node_show, R.string.screen_node_show_hint),
    Dot(R.string.screen_node_dot, R.string.screen_node_dot_hint),
    Board(R.string.screen_node_board, R.string.screen_node_board_hint),
}

@Composable
internal fun SetupNetworkHelp(back: () -> Unit) {
    var selected by remember { mutableStateOf<NetworkGuide?>(null) }
    NetworkGuide.entries.forEach { guide ->
        OutlinedButton(stringResource(guide.label), { selected = guide.takeUnless { selected == it } }, Modifier.fillMaxWidth())
        if (guide == selected) {
            Surface(color = ElementTheme.colors.bgSubtlePrimary, shape = RoundedCornerShape(16.dp)) {
                Text(
                    stringResource(guide.hint), Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    style = ElementTheme.typography.fontBodyMdRegular,
                )
            }
        }
    }
    Text(stringResource(R.string.screen_node_network_change), style = ElementTheme.typography.fontBodySmRegular)
    Button(stringResource(R.string.screen_node_methods), back, Modifier.fillMaxWidth())
}

internal class SearchPreviews : PreviewParameterProvider<SearchState> {
    override val values = sequenceOf(
        SearchState.Searching(), SearchState.Searching(listOf("192.168.10.2:8443", "192.168.10.3:8443")),
        SearchState.Finished, SearchState.Unavailable,
    )
}

@PreviewsDayNight
@Composable
internal fun NearbyPreview(@PreviewParameter(SearchPreviews::class) state: SearchState) = ElementPreview {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        NearbyPanel(state, {}, {}, {})
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Button
import kotlinx.coroutines.flow.Flow

@Composable
internal fun GoogleTvSearch(
    onCheckOffers: (() -> Unit)? = null,
    discover: (Context) -> Flow<List<String>> = ::localGoogleTv,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val initial = TvState(if (Build.VERSION.SDK_INT >= 33) TvStage.Idle else TvStage.Unsupported)
    var state by remember { mutableStateOf(initial) }
    var attempt by remember { mutableStateOf<Any?>(null) }
    var awaitingPermission by remember { mutableStateOf(false) }

    fun stop() {
        attempt = null
        awaitingPermission = false
        state = initial
    }

    fun start() {
        if (attempt != null || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        state = TvState(TvStage.Searching)
        attempt = Any()
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (awaitingPermission) {
            awaitingPermission = false
            if (granted) start() else state = TvState(TvStage.Permission)
        }
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) stop()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val current = attempt
    LaunchedEffect(current) {
        if (current != null) {
            searchGoogleTv(discover(context)) {
                if (attempt === current) {
                    state = it
                    if (it.stage != TvStage.Searching) attempt = null
                }
            }
        }
    }
    GoogleTvContent(state, onCheckOffers = onCheckOffers?.let { check ->
        {
            stop()
            check()
        }
    }) {
        when {
            attempt != null -> stop()
            awaitingPermission || Build.VERSION.SDK_INT < 33 -> Unit
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
                context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED -> {
                awaitingPermission = true
                permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }
            else -> start()
        }
    }
}

@Composable
private fun GoogleTvContent(state: TvState, onCheckOffers: (() -> Unit)?, action: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        InventoryHeading(stringResource(R.string.screen_inventory_tv_station))
        InventoryNote(R.string.screen_inventory_tv_hint)
        if (onCheckOffers != null) {
            TextButton(onClick = onCheckOffers, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.screen_inventory_tv_check_offers))
            }
        } else {
            InventoryNote(R.string.screen_inventory_read_only_hint)
        }
        InventoryHeading(stringResource(R.string.screen_inventory_tv_phone))
        if (state.stage != TvStage.Unsupported) {
            InventoryNote(R.string.screen_inventory_tv_private)
            val label = if (state.stage == TvStage.Searching) R.string.screen_inventory_tv_stop else R.string.screen_inventory_tv_search
            Button(stringResource(label), action, Modifier.fillMaxWidth())
        }
        val message = when (state.stage) {
            TvStage.Idle -> null
            TvStage.Searching -> R.string.screen_inventory_tv_searching
            TvStage.Finished -> if (state.names.isEmpty()) R.string.screen_inventory_tv_empty else R.string.screen_inventory_tv_last
            TvStage.Unsupported -> R.string.screen_inventory_tv_unsupported
            TvStage.Permission -> R.string.screen_inventory_tv_permission
            TvStage.WifiRequired -> R.string.screen_inventory_tv_wifi
            TvStage.NetworkChanged -> R.string.screen_inventory_tv_changed
            TvStage.Unavailable -> R.string.screen_inventory_tv_error
        }
        if (message != null) {
            Text(
                stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = ElementTheme.typography.fontBodySmRegular,
            )
        }
        state.names.forEach { Text(it, style = ElementTheme.typography.fontBodyLgMedium) }
    }
}

internal class TvPreviews : PreviewParameterProvider<TvState> {
    override val values = TvStage.entries.asSequence().map { TvState(it) } +
        sequenceOf(TvState(TvStage.Searching, listOf("Demo TV")), TvState(TvStage.Finished, listOf("Demo TV")))
}

@PreviewsDayNight
@Composable
internal fun GoogleTvPreview(@PreviewParameter(TvPreviews::class) state: TvState) = ElementPreview {
    GoogleTvContent(state, onCheckOffers = {}) {}
}

@PreviewsDayNight
@Composable
internal fun GoogleTvReadOnlyPreview() = ElementPreview {
    GoogleTvContent(TvState(TvStage.WifiRequired), onCheckOffers = null) {}
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.libraries.designsystem.theme.components.Button

private fun InventoryItem.group() = when (kind) {
    "vehicle", "dashcam" -> DeviceGroup.Vehicle
    "media_receiver", "television" -> DeviceGroup.Media
    "speaker" -> DeviceGroup.Sound
    "thermostat" -> DeviceGroup.Heating
    "ev_charger" -> DeviceGroup.Charging
    else -> null
}

@StringRes
internal fun InventoryItem.label() = when (kind) {
    "dashcam" -> R.string.screen_inventory_camera
    "computer" -> R.string.screen_inventory_computer
    "light" -> R.string.screen_inventory_light
    "switch" -> R.string.screen_inventory_switch
    else -> group()?.label ?: R.string.screen_inventory_generic
}

@Composable
internal fun InventoryItem.icon(): ImageVector = when (kind) {
    "dashcam" -> CompoundIcons.VideoCall()
    "computer" -> CompoundIcons.Computer()
    "switch" -> CompoundIcons.AdvancedSettings()
    "light" -> CompoundIcons.Home()
    else -> group()?.icon() ?: CompoundIcons.Devices()
}

@Composable
private fun DeviceGroup.icon() = when (this) {
    DeviceGroup.Vehicle -> CompoundIcons.LocationNavigator()
    DeviceGroup.Media -> CompoundIcons.Computer()
    DeviceGroup.Sound -> CompoundIcons.VolumeOn()
    DeviceGroup.Heating -> CompoundIcons.Home()
    DeviceGroup.Charging -> CompoundIcons.Time()
    DeviceGroup.Network -> CompoundIcons.Link()
}

@Composable
internal fun AddDevice(stock: PersonalInventory, nav: InventoryNavigation, canPair: Boolean, requestAccess: (() -> Unit)?) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (stock.canManage && stock.offers.isNotEmpty()) {
            InventoryRow(
                stringResource(R.string.screen_inventory_offers), CompoundIcons.Devices(),
                stringResource(R.string.screen_inventory_offers_hint), accent = true,
            ) { nav.open(DevicePage.Offers) }
            InventoryHeading(stringResource(R.string.screen_inventory_physical))
        } else if (stock.canManage) {
            InventoryNote(R.string.screen_inventory_no_offers)
        } else if (requestAccess != null) {
            InventoryNote(R.string.screen_inventory_request_hint)
            Button(stringResource(R.string.screen_assistant_upgrade), requestAccess, Modifier.fillMaxWidth())
        } else {
            InventoryNote(R.string.screen_inventory_read_only_hint)
        }
        if (stock.canManage && stock.sites.isNotEmpty()) {
            val sites = stock.sites.filter { stock.canEdit(it) }
            val pick = nav.proposal?.takeIf { stock.site(it.id)?.editable == true } ?: LocationFilter(null)
            PlaceMenu(R.string.screen_inventory_proposal, stock.filterName(pick), sites.map { it.id to stock.siteLabel(it) }) {
                nav.proposal = LocationFilter(it)
            }
            InventoryNote(R.string.screen_inventory_pending)
        }
        if (canPair) {
            Button(stringResource(R.string.screen_node_title), { nav.open(DevicePage.Setup) }, Modifier.fillMaxWidth())
        } else if (stock.canManage) {
            InventoryNote(R.string.screen_inventory_setup_right)
        }
        InventoryHeading(stringResource(R.string.screen_inventory_more))
        DeviceGroup.entries.forEach { group ->
            InventoryRow(stringResource(group.label), group.icon()) { nav.open(DevicePage.Guide(group)) }
        }
    }
}

@Composable
internal fun CategoryGuide(kind: DeviceGroup, nav: InventoryNavigation, canPair: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (kind) {
            DeviceGroup.Vehicle -> InventoryNote(R.string.screen_node_car_hint)
            DeviceGroup.Sound -> {
                InventoryNote(R.string.screen_node_show_hint)
                InventoryNote(R.string.screen_node_dot_hint)
            }
            DeviceGroup.Network -> InventoryNote(R.string.screen_node_board_hint)
            DeviceGroup.Media -> InventoryRow(
                stringResource(R.string.screen_inventory_google_tv), kind.icon(), stringResource(R.string.screen_inventory_tv_local),
            ) { nav.open(DevicePage.GoogleTv) }
            else -> InventoryNote(R.string.screen_inventory_no_setup)
        }
        if (kind == DeviceGroup.Vehicle || kind == DeviceGroup.Sound) {
            if (canPair) {
                Button(stringResource(R.string.screen_node_title), { nav.open(DevicePage.Setup) }, Modifier.fillMaxWidth())
            } else {
                InventoryNote(R.string.screen_inventory_setup_right)
            }
        }
    }
}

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
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.libraries.designsystem.theme.components.Button

internal fun InventoryItem.group() = when (kind) {
    "vehicle", "dashcam" -> DeviceGroup.Vehicle
    "media_receiver", "television" -> DeviceGroup.Media
    "speaker" -> DeviceGroup.Sound
    "thermostat" -> DeviceGroup.Heating
    "ev_charger" -> DeviceGroup.Charging
    "computer" -> DeviceGroup.Computer
    "switch" -> DeviceGroup.Switch
    "light" -> DeviceGroup.Light
    else -> DeviceGroup.Other
}

@StringRes
internal fun InventoryItem.label() = when (kind) {
    "dashcam" -> R.string.screen_inventory_camera
    else -> group().let { if (it == DeviceGroup.Other) R.string.screen_inventory_generic else it.label }
}

@Composable
internal fun InventoryItem.icon(): ImageVector = when (kind) {
    "dashcam" -> ImageVector.vectorResource(R.drawable.ic_inventory_dashcam)
    "media_receiver" -> ImageVector.vectorResource(R.drawable.ic_inventory_receiver)
    else -> group().icon()
}

@Composable
private fun DeviceGroup.icon() = when (this) {
    DeviceGroup.Vehicle -> ImageVector.vectorResource(R.drawable.ic_inventory_car)
    DeviceGroup.Media -> ImageVector.vectorResource(R.drawable.ic_inventory_tv)
    DeviceGroup.Computer -> CompoundIcons.Computer()
    DeviceGroup.Sound -> CompoundIcons.VolumeOn()
    DeviceGroup.Heating -> ImageVector.vectorResource(R.drawable.ic_inventory_heat)
    DeviceGroup.Light -> ImageVector.vectorResource(R.drawable.ic_inventory_light)
    DeviceGroup.Charging -> ImageVector.vectorResource(R.drawable.ic_inventory_charge)
    DeviceGroup.Network -> ImageVector.vectorResource(R.drawable.ic_inventory_network)
    DeviceGroup.Switch -> ImageVector.vectorResource(R.drawable.ic_inventory_switch)
    DeviceGroup.Other -> CompoundIcons.Devices()
}

@Composable
internal fun InventoryOfferEntry(
    stock: PersonalInventory,
    nav: InventoryNavigation,
    requestAccess: (() -> Unit)?,
    fromList: Boolean,
    personalOnly: Boolean,
    canPair: Boolean,
) {
    val count = stock.visibleOffers.size
    when {
        count > 0 -> {
            val label = if (fromList) stringResource(R.string.screen_inventory_share_count, count) else stringResource(R.string.screen_inventory_offers)
            InventoryRow(label, CompoundIcons.Devices(), stringResource(R.string.screen_inventory_offers_hint), accent = true) {
                nav.open(DevicePage.Offers)
            }
        }
        stock.canAccept -> InventoryNote(R.string.screen_inventory_no_offers)
        requestAccess != null -> {
            InventoryNote(if (personalOnly) R.string.request_personal_hint else R.string.screen_inventory_request_hint)
            val label = if (personalOnly) R.string.request_personal_pairing else R.string.screen_assistant_upgrade
            Button(stringResource(label), requestAccess, Modifier.fillMaxWidth())
        }
        canPair -> InventoryNote(R.string.screen_inventory_pair_only_hint)
        else -> InventoryNote(R.string.screen_inventory_read_only_hint)
    }
}

@Composable
internal fun AddDevice(
    stock: PersonalInventory,
    nav: InventoryNavigation,
    canPair: Boolean,
    requestAccess: (() -> Unit)?,
    personalOnly: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        InventoryOfferEntry(stock, nav, requestAccess, fromList = false, personalOnly = personalOnly, canPair = canPair)
        if (stock.visibleOffers.isNotEmpty()) InventoryHeading(stringResource(R.string.screen_inventory_physical))
        if (stock.canManage && stock.sites.isNotEmpty()) {
            val sites = stock.sites.filter { stock.canEdit(it) }
            val pick = nav.proposal?.takeIf { stock.site(it.id)?.editable == true } ?: LocationFilter(null)
            PlaceMenu(R.string.screen_inventory_proposal, stock.filterName(pick), sites.map { it.id to stock.siteLabel(it) }) {
                nav.proposal = LocationFilter(it)
            }
            InventoryNote(R.string.screen_inventory_pending)
        }
        if (canPair) {
            Button(stringResource(R.string.screen_node_title), { nav.open(DevicePage.Setup()) }, Modifier.fillMaxWidth())
        } else if (stock.canManage) {
            InventoryNote(R.string.screen_inventory_setup_right)
        }
        InventoryHeading(stringResource(R.string.screen_inventory_more))
        val counts = stock.visibleOffers.groupingBy { it.group() }.eachCount()
        DeviceGroup.entries.forEach { group ->
            val count = counts[group] ?: 0
            if (count > 0 || !group.requiresOffer) {
                val detail = if (count > 0) stringResource(R.string.screen_inventory_share_count, count) else null
                InventoryRow(stringResource(group.label), group.icon(), detail) { nav.open(DevicePage.Guide(group)) }
            }
        }
    }
}

@Composable
internal fun CategoryGuide(kind: DeviceGroup, nav: InventoryNavigation, canPair: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (kind) {
            DeviceGroup.Vehicle -> {
                InventoryHeading(stringResource(R.string.screen_node_car))
                InventoryNote(R.string.screen_node_car_hint)
            }
            DeviceGroup.Sound -> {
                InventoryHeading(stringResource(R.string.screen_node_show))
                InventoryNote(R.string.screen_node_show_hint)
                InventoryHeading(stringResource(R.string.screen_node_dot))
                InventoryNote(R.string.screen_node_dot_hint)
            }
            DeviceGroup.Network -> InventoryNote(R.string.screen_node_board_hint)
            DeviceGroup.Media -> InventoryRow(
                stringResource(R.string.screen_inventory_google_tv), kind.icon(), stringResource(R.string.screen_inventory_tv_local),
            ) { nav.open(DevicePage.GoogleTv) }
            DeviceGroup.Charging -> InventoryNote(R.string.screen_inventory_charger_setup)
            DeviceGroup.Heating -> InventoryNote(R.string.screen_inventory_no_setup)
            else -> Unit
        }
        if (kind == DeviceGroup.Vehicle || kind == DeviceGroup.Sound) {
            if (canPair) {
                Button(stringResource(R.string.screen_node_title), { nav.open(DevicePage.Setup(kind)) }, Modifier.fillMaxWidth())
            } else {
                InventoryNote(R.string.screen_inventory_setup_right)
            }
        }
    }
}

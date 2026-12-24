// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.designsystem.theme.components.Button

@Composable
private fun DeviceOffer.subtitle(stock: PersonalInventory) = stringResource(
    R.string.screen_inventory_offer_source,
    listOfNotNull(stock.filterName(LocationFilter(siteId)), stock.assignedRoom(roomId, room)).joinToString(" · "),
    provider,
)

internal val PersonalInventory.visibleOffers: List<DeviceOffer>
    get() = if (canManage) offers else emptyList()

internal fun LazyListScope.offeredDevices(stock: PersonalInventory, nav: InventoryNavigation, group: DeviceGroup? = null) {
    val matching = stock.visibleOffers.filter { group == null || it.group() == group }
    if (matching.isEmpty()) {
        when {
            group == null || group.requiresOffer -> item { InventoryNote(R.string.screen_inventory_offer_gone) }
            stock.canManage && group != DeviceGroup.Network -> item { InventoryNote(R.string.screen_inventory_category_empty) }
        }
        return
    }
    matching.groupBy { if (group == null) it.label() else R.string.screen_inventory_offers }.forEach { (category, offers) ->
        item("category:$category") { InventoryHeading(stringResource(category)) }
        items(offers, key = { "offer:" + it.id }) { offer ->
            InventoryRow(stock.display(offer), offer.icon(), offer.subtitle(stock)) {
                nav.open(DevicePage.Accept(offer.id, stock.revision, group))
            }
        }
    }
}

@Composable
internal fun ConfirmOffer(
    page: DevicePage.Accept,
    stock: PersonalInventory,
    nav: InventoryNavigation,
    linked: InventoryItem?,
    update: (InventoryEdit) -> Unit,
) {
    val offer = stock.offers.singleOrNull { it.id == page.id }
    if (!stock.canManage || stock.revision != page.revision || offer == null || (nav.chooseAfterSetup && linked !== offer)) {
        InventoryNote(R.string.screen_inventory_offer_gone)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        InventoryHeading(stringResource(offer.label()))
        Text(stock.display(offer), style = ElementTheme.typography.fontHeadingLgBold)
        Text(offer.subtitle(stock))
        AgentPermissions(offer)
        InventoryNote(R.string.screen_inventory_accept_hint)
        Button(
            stringResource(R.string.screen_inventory_accept),
            {
                nav.afterEdit(offer)
                update(InventoryEdit.Accept(offer.id))
            },
            Modifier.fillMaxWidth(),
        )
        TextButton(onClick = { nav.back() }) { Text(stringResource(R.string.screen_inventory_cancel)) }
    }
}

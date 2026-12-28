// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonSkippableComposable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.libraries.designsystem.theme.components.Button

internal class InventoryRecheck(
    val state: InventoryLink.Pending.State,
    val resumeReview: (() -> Unit)? = null,
    val refresh: () -> Unit,
)

// A setup match belongs to one read. Equal inventory values can still invalidate it.
@NonSkippableComposable
@Composable
internal fun InventoryView(
    stock: PersonalInventory,
    nav: InventoryNavigation,
    canPair: Boolean,
    notice: InventoryNotice?,
    back: () -> Unit,
    refresh: () -> Unit,
    update: (InventoryEdit) -> Unit,
    match: InventoryMatch? = null,
    recheck: InventoryRecheck? = null,
    requestAccess: (() -> Unit)? = null,
    personalOnly: Boolean = false,
) {
    val page = nav.page
    val addLabel = if (stock.canAccept || canPair) R.string.screen_inventory_add else R.string.screen_inventory_browse
    val linked = if (nav.chooseAfterSetup) match?.forStock(stock) else null
    val retry = recheck?.takeIf { nav.chooseAfterSetup && page == DevicePage.List }
    LaunchedEffect(stock, notice) { nav.reconcile(stock, notice) }
    val up = { if (!nav.back()) back() }
    BackHandler(onBack = up)
    Surface(color = ElementTheme.colors.bgCanvasDefault, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = up) { Text(stringResource(R.string.screen_inventory_back)) }
                val browsingOffers = page == DevicePage.Add || page == DevicePage.Offers || page is DevicePage.Guide
                val browsingInventory = page == DevicePage.List || page == DevicePage.Places || page is DevicePage.Detail
                if (browsingInventory || (stock.canAccept && browsingOffers)) {
                    TextButton(onClick = retry?.refresh ?: refresh) { Text(stringResource(R.string.screen_assistant_refresh)) }
                }
            }
            when (notice) {
                InventoryNotice.Unconfirmed -> InventoryNote(R.string.screen_inventory_conflict)
                InventoryNotice.ChangeDenied -> InventoryNote(R.string.screen_inventory_change_denied)
                InventoryNotice.SiteRemovalDenied -> InventoryNote(R.string.screen_inventory_site_removal_denied)
                null -> Unit
            }
            // Never revive confirmation dialogs or unsaved edits after a change of authority.
            key(page, stock.revision, stock.canManage, stock.canAccept) {
                val state = when (page) {
                    DevicePage.List -> nav.list
                    DevicePage.Places -> nav.places
                    else -> rememberLazyListState()
                }
                val groups = remember(stock, nav.filter) { stock.grouped(nav.filter) }
                LazyColumn(
                    state = state, verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp),
                ) {
                    item("heading") {
                        Text(
                            stringResource(page.heading(addLabel)), Modifier.padding(bottom = 12.dp).semantics { heading() },
                            style = ElementTheme.typography.fontHeadingLgBold,
                        )
                    }
                    when (page) {
                        DevicePage.List -> {
                            if (nav.chooseAfterSetup) item("proposal") {
                                if (match != null && linked != null) {
                                    InventoryNote(
                                        if (match.connected) R.string.screen_inventory_link_connected else R.string.screen_inventory_link_offline
                                    )
                                    SetupMatchRow(linked, stock, nav)
                                } else {
                                    val hint = when (retry?.state) {
                                        null -> R.string.screen_inventory_pick
                                        InventoryLink.Pending.State.Paired -> R.string.screen_inventory_link_pending
                                        InventoryLink.Pending.State.Assigned -> R.string.screen_inventory_link_assigned
                                        InventoryLink.Pending.State.AwaitingPairing,
                                        InventoryLink.Pending.State.Unavailable -> R.string.screen_inventory_link_unavailable
                                    }
                                    InventoryNote(hint)
                                    if (hint == R.string.screen_inventory_link_unavailable && canPair) {
                                        retry?.resumeReview?.let { resume ->
                                            InventoryNote(R.string.screen_inventory_review_hint)
                                            TextButton(onClick = resume) { Text(stringResource(R.string.screen_inventory_resume_review)) }
                                        }
                                    }
                                }
                                TextButton(onClick = nav::done) { Text(stringResource(R.string.screen_inventory_dismiss_hint)) }
                            }
                            // Offers apply across locations. Keep the specific setup result first until dismissed.
                            val showAccess = !stock.canAccept && (stock.devices.isEmpty() || personalOnly && requestAccess != null)
                            val showEntry = !nav.chooseAfterSetup && (stock.visibleOffers.isNotEmpty() || showAccess)
                            if (showEntry) item("offers") {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    InventoryOfferEntry(stock, nav, requestAccess, fromList = true, personalOnly = personalOnly, canPair = canPair)
                                }
                            }
                            if (stock.sites.isNotEmpty()) item("filter") {
                                InventoryRow(stock.filterName(nav.filter), CompoundIcons.LocationPin(), accent = true) { nav.open(DevicePage.Filter) }
                            } else item("start") {
                                InventoryNote(R.string.screen_inventory_empty_sites)
                                if (stock.canManage) InventoryRow(stringResource(R.string.screen_inventory_create), CompoundIcons.Plus()) {
                                    nav.open(DevicePage.Location(null))
                                }
                            }
                            if (groups.isEmpty() && (!showEntry || stock.devices.isNotEmpty())) {
                                item("empty") { InventoryNote(R.string.screen_inventory_empty) }
                            }
                            groups.forEach { group ->
                                if (stock.sites.isNotEmpty()) item("site:" + (group.site?.id ?: "")) {
                                    InventoryHeading(stock.filterName(LocationFilter(group.site?.id)))
                                }
                                items(group.devices, key = { "device:" + it.id }) { device ->
                                    val room = stock.assignedRoom(device.roomId, device.room)
                                    val label = stringResource(device.label())
                                    InventoryRow(
                                        stock.display(device), device.icon(), listOfNotNull(room, label).joinToString(" · "),
                                        notice = if (device.placementPending) R.string.screen_inventory_access_paused else null,
                                    ) {
                                        nav.open(DevicePage.Detail(device.selection))
                                    }
                                }
                            }
                            item("add") {
                                Button(stringResource(addLabel), { nav.open(DevicePage.Add) }, Modifier.fillMaxWidth())
                            }
                        }
                        DevicePage.Filter -> {
                            item { InventoryNote(R.string.screen_inventory_filter_hint) }
                            item { FilterRow(stock, nav, null) }
                            items(stock.sites) { FilterRow(stock, nav, LocationFilter(it.id)) }
                            item { FilterRow(stock, nav, LocationFilter(null)) }
                            item {
                                InventoryRow(stringResource(R.string.screen_inventory_manage), CompoundIcons.Settings()) { nav.open(DevicePage.Places) }
                            }
                        }
                        DevicePage.Places -> {
                            if (stock.sites.isEmpty()) item { InventoryNote(R.string.screen_inventory_empty_sites) }
                            items(stock.sites, key = { "place:" + it.id }) { site ->
                                InventoryRow(
                                    stock.siteLabel(site), CompoundIcons.Home(),
                                    when {
                                        stock.canEdit(site) -> null
                                        stock.canArrangeAt(site) -> stringResource(R.string.site_arrange)
                                        else -> stringResource(R.string.screen_inventory_read)
                                    },
                                ) { nav.open(DevicePage.Location(site.id)) }
                            }
                            if (stock.canManage) item {
                                Button(
                                    stringResource(R.string.screen_inventory_create), { nav.open(DevicePage.Location(null)) }, Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        is DevicePage.Location -> locationEditor(page, stock, nav, update)
                        is DevicePage.Room -> item { RoomEditor(page, stock, nav, update) }
                        is DevicePage.Detail -> item { DeviceDetail(page, stock, nav) }
                        is DevicePage.Move -> item {
                            key(stock.revision, linked) { DeviceAssignment(page, stock, nav, linked, update) }
                        }
                        DevicePage.Add -> item { AddDevice(stock, nav, canPair, requestAccess, personalOnly) }
                        DevicePage.Offers -> offeredDevices(stock, nav)
                        DevicePage.GoogleTv -> item {
                            key(nav) {
                                val checkOffers: () -> Unit = {
                                    if (nav.page == DevicePage.GoogleTv) {
                                        nav.back()
                                        refresh()
                                    }
                                }
                                GoogleTvSearch(onCheckOffers = checkOffers.takeIf { stock.canAccept })
                            }
                        }
                        is DevicePage.Accept -> item { ConfirmOffer(page, stock, nav, linked, update) }
                        is DevicePage.Guide -> {
                            if (!page.kind.requiresOffer) item { CategoryGuide(page.kind, nav, canPair) }
                            offeredDevices(stock, nav, page.kind)
                        }
                        is DevicePage.Setup -> item { InventoryNote(R.string.screen_inventory_setup_right) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SetupMatchRow(item: InventoryItem, stock: PersonalInventory, nav: InventoryNavigation) {
    val action = when (item) {
        is PersonalDevice -> R.string.screen_inventory_setup_details
        is DeviceOffer -> R.string.screen_inventory_setup_offer
    }
    val location = stock.placementLabel(item)
    InventoryRow(
        stringResource(action), item.icon(), listOf(stock.display(item), location, item.provider).joinToString(" · "),
        accent = true,
        notice = if (item is PersonalDevice && item.placementPending) R.string.screen_inventory_access_paused else null,
    ) {
        nav.open(
            when (item) {
                is PersonalDevice -> DevicePage.Detail(item.selection)
                is DeviceOffer -> DevicePage.Accept(item.id, stock.revision)
            },
        )
    }
}

@Composable
private fun FilterRow(stock: PersonalInventory, nav: InventoryNavigation, filter: LocationFilter?) {
    InventoryRow(
        stock.filterName(filter), CompoundIcons.LocationPin(),
        if (nav.filter == filter) stringResource(R.string.screen_inventory_current) else null,
    ) { nav.select(filter) }
}

@StringRes
private fun DevicePage.heading(@StringRes addLabel: Int) = when (this) {
    DevicePage.List -> R.string.screen_inventory_title
    DevicePage.Filter -> R.string.screen_inventory_filter
    DevicePage.Places -> R.string.screen_inventory_places
    is DevicePage.Location -> if (id == null) R.string.screen_inventory_create else R.string.screen_inventory_edit
    is DevicePage.Room -> if (id == null) R.string.screen_inventory_create_room else R.string.screen_inventory_edit_room
    is DevicePage.Detail -> R.string.screen_inventory_generic
    is DevicePage.Move -> R.string.screen_inventory_move
    DevicePage.Add -> addLabel
    is DevicePage.Setup -> R.string.screen_inventory_add
    DevicePage.Offers, is DevicePage.Accept -> R.string.screen_inventory_offers
    DevicePage.GoogleTv -> R.string.screen_inventory_google_tv
    is DevicePage.Guide -> kind.label
}

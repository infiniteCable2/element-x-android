// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.libraries.designsystem.theme.components.Button

internal fun LazyListScope.locationEditor(
    page: DevicePage.Location,
    stock: PersonalInventory,
    nav: InventoryNavigation,
    update: (InventoryEdit) -> Unit,
) {
    val site = stock.site(page.id)
    if (page.id != null && site == null) {
        item { InventoryNote(R.string.screen_inventory_missing) }
        return
    }
    val editable = if (site == null) stock.canManage else stock.canEdit(site)
    if (site != null && !editable && stock.canArrangeAt(site)) {
        item { InventoryHeading(stock.siteLabel(site)) }
        item { InventoryNote(R.string.site_arrange_hint) }
    } else item {
        NameEditor(
            site?.name, site?.let { stock.siteLabel(it) }, editable, site != null && stock.emptySite(site.id),
            onRemove = {
                nav.back()
                update(InventoryEdit.RemoveSite(requireNotNull(site).id))
            },
            onSave = {
                if (site == null) nav.back()
                update(if (site == null) InventoryEdit.CreateSite(it) else InventoryEdit.RenameSite(site.id, it))
            },
        )
    }
    if (site == null) return
    val rooms = stock.rooms.filter { it.siteId == site.id }
    item { InventoryHeading(stringResource(R.string.screen_inventory_rooms)) }
    if (rooms.isEmpty()) item { InventoryNote(R.string.screen_inventory_empty_rooms) }
    items(rooms, key = { "room:" + it.id }) { room ->
        if (stock.canArrangeAt(site)) {
            InventoryRow(stock.roomLabel(room), CompoundIcons.Room()) { nav.open(DevicePage.Room(site.id, room.id)) }
        } else {
            Text(stock.roomLabel(room))
        }
    }
    if (stock.canArrangeAt(site)) item {
        InventoryRow(stringResource(R.string.screen_inventory_create_room), CompoundIcons.Plus()) { nav.open(DevicePage.Room(site.id, null)) }
    }
}

@Composable
internal fun RoomEditor(page: DevicePage.Room, stock: PersonalInventory, nav: InventoryNavigation, update: (InventoryEdit) -> Unit) {
    val site = stock.site(page.siteId) ?: return InventoryNote(R.string.screen_inventory_missing)
    val room = stock.room(page.id)?.takeIf { it.siteId == site.id }
    if (page.id != null && room == null) return InventoryNote(R.string.screen_inventory_missing)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        InventoryHeading(stock.siteLabel(site))
        if (room != null && stock.canArrangeAt(site)) {
            val reason = when {
                stock.hasOffer(room) -> R.string.screen_inventory_room_offer
                stock.hasLegacyDevice(room) -> R.string.screen_inventory_room_legacy
                stock.hasFixedDevice(room) -> R.string.screen_inventory_room_fixed_device
                else -> null
            }
            if (reason != null) {
                Text(stock.roomLabel(room))
                InventoryNote(reason)
                return@Column
            }
        }
        NameEditor(
            room?.name, room?.let { stock.roomLabel(it) }, stock.canArrangeAt(site), room != null && stock.emptyRoom(room),
            onRemove = {
                nav.back()
                update(InventoryEdit.RemoveRoom(requireNotNull(room).id))
            },
            onSave = {
                nav.back()
                update(if (room == null) InventoryEdit.CreateRoom(site.id, it) else InventoryEdit.RenameRoom(room.id, it))
            },
        )
    }
}

@Composable
private fun NameEditor(
    original: String?,
    displayName: String?,
    editable: Boolean,
    removable: Boolean,
    onRemove: () -> Unit,
    onSave: (String) -> Unit,
) {
    var name by remember(original) { mutableStateOf(original.orEmpty()) }
    var confirm by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!editable) {
            Text(displayName.orEmpty())
            InventoryNote(R.string.screen_inventory_read)
            return@Column
        }
        if (displayName != null && displayName != original) InventoryHeading(displayName)
        OutlinedTextField(
            value = name, onValueChange = { if (it.length <= 48) name = it }, modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.screen_inventory_name)) }, singleLine = true,
            isError = name.isNotEmpty() && !validInventoryName(name),
        )
        Button(
            stringResource(R.string.screen_inventory_save), { onSave(name.trim()) }, Modifier.fillMaxWidth(),
            enabled = validInventoryName(name) && name.trim() != original,
        )
        if (original != null) {
            if (!removable) {
                InventoryNote(R.string.screen_inventory_not_empty)
            } else {
                TextButton(onClick = { confirm = true }) { Text(stringResource(R.string.screen_inventory_remove)) }
                if (confirm) AlertDialog(
                    onDismissRequest = { confirm = false },
                    text = { Text(stringResource(R.string.screen_inventory_remove_check, displayName ?: original)) },
                    confirmButton = {
                        TextButton(onClick = {
                            confirm = false
                            onRemove()
                        }) { Text(stringResource(R.string.screen_inventory_remove)) }
                    },
                    dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.screen_inventory_cancel)) } },
                )
            }
        }
    }
}

@Composable
internal fun DeviceDetail(page: DevicePage.Detail, stock: PersonalInventory, nav: InventoryNavigation) {
    val device = page.selection.resolve(stock) ?: return InventoryNote(R.string.screen_inventory_missing)
    val assigned = stock.placementLabel(device)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stock.display(device), style = io.element.android.compound.theme.ElementTheme.typography.fontHeadingSmMedium)
        Text(stringResource(device.label()) + " · " + device.provider)
        if (device.placementPending) PlacementNotice(R.string.screen_inventory_placement_pending)
        if (stock.canMove(device)) {
            InventoryRow(stringResource(R.string.screen_inventory_move), CompoundIcons.LocationPin(), assigned, accent = true) {
                nav.open(DevicePage.Move(page.selection))
            }
        } else {
            Text(assigned)
        }
        InventoryHeading(stringResource(R.string.screen_inventory_access))
        InventoryNote(if (stock.canMove(device)) R.string.screen_inventory_enabled else R.string.screen_inventory_read)
        AgentPermissions(device)
        if (!device.placementPending && AgentGrant.Read in device.agentGrants.orEmpty()) {
            device.statusPath?.let { path ->
                InventoryHeading(stringResource(R.string.screen_inventory_status_path))
                InventoryNote(
                    when (path) {
                        StatusPath.Stationary -> R.string.screen_inventory_stationary
                        StatusPath.Mobile -> R.string.screen_inventory_mobile
                        StatusPath.Unavailable -> R.string.screen_inventory_no_node
                    }
                )
            }
        }
    }
}

@Composable
internal fun DeviceAssignment(
    page: DevicePage.Move,
    stock: PersonalInventory,
    nav: InventoryNavigation,
    linked: InventoryItem?,
    update: (InventoryEdit) -> Unit,
) {
    val device = page.selection.resolve(stock)?.takeIf(stock::canMove) ?: return InventoryNote(R.string.screen_inventory_missing)
    val suggested = if (linked === device && device.siteId == null) stock.site(nav.proposal?.id)?.takeIf(stock::canEdit) else null
    var site by remember(device) { mutableStateOf(suggested?.id ?: device.siteId) }
    var room by remember(device) { mutableStateOf(device.roomId) }
    var legacy by remember(device) { mutableStateOf(device.room.takeIf { device.roomId == null }) }
    val sites = stock.sites.filter(stock::canArrangeAt)
    val rooms = stock.rooms.filter { it.siteId == site }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stock.display(device))
        PlaceMenu(
            R.string.screen_inventory_location, stock.filterName(LocationFilter(site)), sites.map { it.id to stock.siteLabel(it) },
            allowNone = stock.canManage,
        ) { id ->
            if (site != id) {
                room = null
                legacy = null
            }
            site = id
        }
        if (site != null) PlaceMenu(
            R.string.screen_inventory_room, stock.assignedRoom(room, legacy) ?: stringResource(R.string.screen_inventory_no_room),
            rooms.map { it.id to stock.roomLabel(it) }, room = true,
        ) {
            legacy = null
            room = it
        }
        val siteChanged = site != device.siteId
        if (siteChanged || device.placementPending) {
            PlacementNotice(
                if (siteChanged) R.string.screen_inventory_effect else R.string.screen_inventory_placement_pending,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Button(
            stringResource(R.string.screen_inventory_save), {
                nav.afterEdit(device)
                update(InventoryEdit.Move(device.id, site, room))
            }, Modifier.fillMaxWidth(),
            enabled = (site == null && stock.canManage || sites.any { it.id == site }) &&
                (siteChanged || room != device.roomId || device.roomId == null && device.room != legacy),
        )
    }
}

@Composable
internal fun PlaceMenu(
    @StringRes label: Int,
    current: String,
    entries: List<Pair<String, String>>,
    room: Boolean = false,
    allowNone: Boolean = true,
    onPick: (String?) -> Unit,
) {
    var opened by remember { mutableStateOf(false) }
    InventoryRow(stringResource(label), if (room) CompoundIcons.Room() else CompoundIcons.LocationPin(), current, true) { opened = true }
    if (opened) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { opened = false }) {
            androidx.compose.material3.Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp)) {
                androidx.compose.foundation.lazy.LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    if (allowNone) item {
                        TextButton(onClick = {
                            opened = false
                            onPick(null)
                        }) { Text(stringResource(if (room) R.string.screen_inventory_no_room else R.string.screen_inventory_none)) }
                    }
                    items(entries, key = { it.first }) { entry ->
                        TextButton(onClick = {
                            opened = false
                            onPick(entry.first)
                        }) { Text(entry.second) }
                    }
                }
            }
        }
    }
}

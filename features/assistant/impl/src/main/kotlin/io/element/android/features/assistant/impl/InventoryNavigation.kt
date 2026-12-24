// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal class InventorySessions {
    private var owner: SetupOffer? = null
    private var current: InventoryNavigation? = null

    fun navigation(next: SetupOffer, sites: Boolean): InventoryNavigation {
        val existing = current
        if (existing != null && owner?.operator == next.operator && owner?.target == next.target) return existing
        owner = next
        return InventoryNavigation(sites).also { current = it }
    }
}

// Follow a device across edits and status changes, but never a replacement of another kind or provider.
internal data class InventorySelection(val id: String, val kind: String, val provider: String) {
    fun resolve(stock: PersonalInventory): PersonalDevice? =
        stock.devices.singleOrNull { it.id == id }?.takeIf { it.kind == kind && it.provider == provider }
}

internal val InventoryItem.selection get() = InventorySelection(id, kind, provider)

internal sealed interface DevicePage {
    data object List : DevicePage
    data object Filter : DevicePage
    data object Places : DevicePage
    data class Location(val id: String?) : DevicePage
    data class Room(val siteId: String, val id: String?) : DevicePage
    data class Detail(val selection: InventorySelection) : DevicePage
    data class Move(val selection: InventorySelection) : DevicePage
    data object Add : DevicePage
    data object Offers : DevicePage
    data object GoogleTv : DevicePage
    data class Accept(val id: String, val revision: String, val fromGroup: DeviceGroup? = null) : DevicePage
    data class Guide(val kind: DeviceGroup) : DevicePage
    data class Setup(val fromGroup: DeviceGroup? = null) : DevicePage
}

internal enum class DeviceGroup(val label: Int, val requiresOffer: Boolean = false) {
    Vehicle(R.string.screen_inventory_vehicle),
    Media(R.string.screen_inventory_tv),
    Sound(R.string.screen_inventory_sound),
    Heating(R.string.screen_inventory_heat),
    Charging(R.string.screen_inventory_charger),
    Network(R.string.screen_inventory_network),
    Light(R.string.screen_inventory_light, requiresOffer = true),
    Switch(R.string.screen_inventory_switch, requiresOffer = true),
    Computer(R.string.screen_inventory_computer, requiresOffer = true),
    Other(R.string.screen_inventory_other_devices, requiresOffer = true),
}

internal data class LocationFilter(val id: String?) // null id means explicitly unassigned. No filter means all.
internal data class DeviceGroupRows(val site: Site?, val devices: List<PersonalDevice>)

internal fun PersonalInventory.grouped(filter: LocationFilter?): List<DeviceGroupRows> {
    val groups = devices.groupBy { it.siteId }
    return (sites + listOf(null)).mapNotNull { site ->
        if (filter != null && filter.id != site?.id) return@mapNotNull null
        groups[site?.id]?.let { DeviceGroupRows(site, it) }
    }
}

/** Foreground only. Selection never crosses an operator, profile target or activity. */
internal class InventoryNavigation(private val sitesOnly: Boolean) {
    private var offersFromList = false
    private var locationFromList = false
    private var pending: InventoryItem? = null
    private val first = if (sitesOnly) DevicePage.Places else DevicePage.List
    var page by mutableStateOf<DevicePage>(first)
        private set
    var filter by mutableStateOf<LocationFilter?>(null)
        private set
    var list by mutableStateOf(LazyListState())
        private set
    val places = LazyListState()
    var proposal by mutableStateOf<LocationFilter?>(null)
    var chooseAfterSetup by mutableStateOf(false)
        private set

    fun select(next: LocationFilter?) {
        pending = null
        if (filter != next) list = LazyListState()
        filter = next
        page = DevicePage.List
    }

    fun afterEdit(item: InventoryItem) {
        done()
        select(null)
        pending = item
    }

    fun reconcile(stock: PersonalInventory, notice: InventoryNotice? = null) {
        // Follow one readback, never the proposed site or a device with a matching name.
        pending?.let { item ->
            pending = null
            val device = item.selection.resolve(stock)
            val denied = item is DeviceOffer && notice == InventoryNotice.ChangeDenied
            if (!denied && device != null) {
                if (stock.sites.isNotEmpty()) select(LocationFilter(device.siteId))
                if (item is DeviceOffer) open(DevicePage.Detail(device.selection))
            }
        }
        if (filter?.id != null && stock.site(filter?.id) == null) {
            filter = null
            list = LazyListState()
        }
        if (proposal?.id != null && stock.site(proposal?.id)?.editable != true) proposal = null
    }

    fun open(next: DevicePage) {
        pending = null
        if (next == DevicePage.Offers) offersFromList = page == DevicePage.List
        if (next is DevicePage.Location) locationFromList = page == DevicePage.List
        if (next == DevicePage.Add) {
            proposal = filter
            chooseAfterSetup = false
        }
        page = next
    }

    fun afterSetup() {
        chooseAfterSetup = true
        select(null)
        list = LazyListState()
    }

    fun done() {
        chooseAfterSetup = false
        proposal = null
        page = DevicePage.List
    }

    fun back(): Boolean {
        page = when (val current = page) {
            DevicePage.List -> return false
            DevicePage.Places -> if (sitesOnly) return false else DevicePage.List
            DevicePage.Filter, DevicePage.Add, is DevicePage.Detail -> DevicePage.List
            is DevicePage.Location -> if (locationFromList) DevicePage.List else DevicePage.Places
            is DevicePage.Room -> DevicePage.Location(current.siteId)
            is DevicePage.Move -> DevicePage.Detail(current.selection)
            DevicePage.GoogleTv -> DevicePage.Guide(DeviceGroup.Media)
            is DevicePage.Accept -> when {
                chooseAfterSetup -> DevicePage.List
                current.fromGroup != null -> DevicePage.Guide(current.fromGroup)
                else -> DevicePage.Offers
            }
            DevicePage.Offers -> if (offersFromList) DevicePage.List else DevicePage.Add
            is DevicePage.Guide -> DevicePage.Add
            is DevicePage.Setup -> current.fromGroup?.let { DevicePage.Guide(it) } ?: DevicePage.Add
        }
        return true
    }
}

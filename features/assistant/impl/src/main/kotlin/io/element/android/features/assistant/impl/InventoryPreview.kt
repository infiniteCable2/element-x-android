// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight

internal class InventoryPreviews : PreviewParameterProvider<DevicePage> {
    private val radio = InventorySelection("d", "speaker", "Demo")
    private val tv = InventorySelection("e", "television", "Demo")
    override val values = sequenceOf(
        DevicePage.List, DevicePage.Filter, DevicePage.Places, DevicePage.Location(null), DevicePage.Location("a"),
        DevicePage.Room("a", "r"), DevicePage.Detail(radio), DevicePage.Move(radio), DevicePage.Add, DevicePage.Guide(DeviceGroup.Network),
        DevicePage.Offers, DevicePage.Accept("tv", "0".repeat(64)),
        DevicePage.Guide(DeviceGroup.Media), DevicePage.GoogleTv,
        DevicePage.Detail(tv), DevicePage.Detail(tv.copy(provider = "Previous")), DevicePage.Accept("light", "0".repeat(64)),
        DevicePage.Guide(DeviceGroup.Light), DevicePage.Guide(DeviceGroup.Charging),
        DevicePage.Guide(DeviceGroup.Vehicle), DevicePage.Guide(DeviceGroup.Sound),
    )
}

@PreviewsDayNight
@Composable
internal fun InventoryPreview(@PreviewParameter(InventoryPreviews::class) page: DevicePage) = ElementPreview {
    val stock = remember {
        PersonalInventory(
            "0".repeat(64), true, listOf(Site("a", "Atelier", true)), listOf(SiteRoom("r", "a", "Studio")),
            listOf(
                PersonalDevice(
                    "d", "Radio", "speaker", "Demo", true, "a", "r", placementPending = true,
                    agentGrants = setOf(AgentGrant.Read, AgentGrant.Control),
                ),
                PersonalDevice("e", "TV", "television", "Demo", false, agentGrants = setOf(AgentGrant.Read), statusPath = StatusPath.Stationary),
            ),
            listOf(
                DeviceOffer("tv", "TV", "television", "Demo", "a", AgentGrant.entries.toSet()),
                DeviceOffer("light", "Leselampe", "light", "Demo", agentGrants = emptySet()),
            ),
        )
    }
    val nav = remember(page) { InventoryNavigation(false).apply { open(page) } }
    InventoryView(stock, nav, true, null, {}, {}, {})
}

@PreviewsDayNight
@Composable
internal fun EmptyInventoryPreview() = ElementPreview {
    val empty = PersonalInventory("0".repeat(64), false, emptyList(), emptyList(), emptyList())
    InventoryView(empty, remember { InventoryNavigation(false) }, false, InventoryNotice.Unconfirmed, {}, {}, {})
}

internal class ConnectionPreviews : PreviewParameterProvider<Boolean> {
    override val values = sequenceOf(true, false)
}

@PreviewsDayNight
@Composable
internal fun InventorySetupReturnPreview(@PreviewParameter(ConnectionPreviews::class) connected: Boolean) = ElementPreview {
    val stock = remember {
        PersonalInventory("0".repeat(64), true, emptyList(), emptyList(), emptyList(), listOf(DeviceOffer("demo", "Radio", "speaker", "Demo")))
    }
    val nav = remember { InventoryNavigation(false).apply { afterSetup() } }
    InventoryView(stock, nav, true, null, {}, {}, {}, InventoryMatch(stock, stock.offers.single(), connected))
}

@PreviewsDayNight
@Composable
internal fun InventoryPendingLinkPreview() = ElementPreview {
    PendingInventoryPreview(InventoryLink.Pending.State.Paired)
}

@PreviewsDayNight
@Composable
internal fun InventoryAssignedLinkPreview() = ElementPreview {
    PendingInventoryPreview(InventoryLink.Pending.State.Assigned)
}

@PreviewsDayNight
@Composable
internal fun InventoryUnverifiedLinkPreview() = ElementPreview {
    PendingInventoryPreview(InventoryLink.Pending.State.Unavailable)
}

@Composable
private fun PendingInventoryPreview(state: InventoryLink.Pending.State) {
    val stock = remember { PersonalInventory("0".repeat(64), true, emptyList(), emptyList(), emptyList()) }
    val nav = remember { InventoryNavigation(false).apply { afterSetup() } }
    InventoryView(stock, nav, true, null, {}, {}, {}, recheck = InventoryRecheck(state) {})
}

@PreviewsDayNight
@Composable
internal fun InventoryAccessPreview() = ElementPreview {
    val stock = PersonalInventory("0".repeat(64), false, emptyList(), emptyList(), emptyList())
    val nav = remember { InventoryNavigation(false).apply { open(DevicePage.Add) } }
    InventoryView(stock, nav, false, null, {}, {}, {}, requestAccess = {})
}

@PreviewsDayNight
@Composable
internal fun SiteRemovalDeniedPreview() = ElementPreview {
    val stock = PersonalInventory("0".repeat(64), true, listOf(Site("home", "Home", true)), emptyList(), emptyList())
    val nav = remember { InventoryNavigation(true) }
    InventoryView(stock, nav, false, InventoryNotice.SiteRemovalDenied, {}, {}, {})
}

@PreviewsDayNight
@Composable
internal fun InventoryChangeDeniedPreview() = ElementPreview {
    val stock = PersonalInventory("0".repeat(64), true, emptyList(), emptyList(), emptyList())
    InventoryView(stock, remember { InventoryNavigation(false) }, false, InventoryNotice.ChangeDenied, {}, {}, {})
}

@PreviewsDayNight
@Composable
internal fun PersonalPairingRequestPreview() = ElementPreview {
    val lamp = PersonalDevice("desk", "Demo", "light", "Demo", false)
    val stock = PersonalInventory("0".repeat(64), false, emptyList(), emptyList(), listOf(lamp))
    InventoryView(stock, remember { InventoryNavigation(false) }, false, null, {}, {}, {}, requestAccess = {}, personalOnly = true)
}

@PreviewsDayNight
@Composable
internal fun PairingWithoutOffersPreview() = ElementPreview {
    val stock = PersonalInventory("0".repeat(64), false, emptyList(), emptyList(), emptyList())
    val nav = remember { InventoryNavigation(false).apply { open(DevicePage.Add) } }
    InventoryView(stock, nav, true, null, {}, {}, {})
}

@PreviewsDayNight
@Composable
internal fun InventoryStartAccessPreview() = ElementPreview {
    val stock = PersonalInventory("0".repeat(64), false, emptyList(), emptyList(), emptyList())
    InventoryView(stock, remember { InventoryNavigation(false) }, false, null, {}, {}, {}, requestAccess = {})
}

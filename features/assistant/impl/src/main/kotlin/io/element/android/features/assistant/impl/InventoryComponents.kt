// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons

@Composable
internal fun PersonalInventory.siteLabel(site: Site) =
    display(site, stringResource(R.string.screen_inventory_all), stringResource(R.string.screen_inventory_none))

@Composable
internal fun PersonalInventory.roomLabel(room: SiteRoom) = display(room, stringResource(R.string.screen_inventory_no_room))

@Composable
internal fun PersonalInventory.assignedRoom(roomId: String?, legacy: String?): String? {
    room(roomId)?.let { return roomLabel(it) }
    if (legacy == null) return null
    return if (legacy.nameKey() == stringResource(R.string.screen_inventory_no_room).nameKey()) {
        stringResource(R.string.screen_inventory_room) + " · " + legacy
    } else {
        legacy
    }
}

@Composable
internal fun PersonalInventory.placementLabel(item: InventoryItem) = listOfNotNull(
    filterName(LocationFilter(item.siteId)),
    assignedRoom(item.roomId, item.room),
).joinToString(" · ")

@Composable
internal fun PersonalInventory.filterName(filter: LocationFilter?) = when {
    filter == null -> stringResource(R.string.screen_inventory_all)
    filter.id == null -> stringResource(R.string.screen_inventory_none)
    else -> site(filter.id)?.let { siteLabel(it) } ?: stringResource(R.string.screen_inventory_all)
}

@Composable
internal fun InventoryNote(@StringRes text: Int) {
    Text(
        stringResource(text), Modifier.padding(vertical = 6.dp),
        style = ElementTheme.typography.fontBodySmRegular, color = ElementTheme.colors.textSecondary,
    )
}

@Composable
internal fun InventoryHeading(title: String) {
    Text(
        title, Modifier.padding(top = 12.dp).semantics { heading() },
        style = ElementTheme.typography.fontBodyMdMedium, color = ElementTheme.colors.textSecondary,
    )
}

@Composable
internal fun AgentPermissions(item: InventoryItem) {
    AgentPermissions(item.agentGrants)
}

@Composable
internal fun AgentPermissions(grants: Set<AgentGrant>?) {
    InventoryHeading(stringResource(R.string.screen_inventory_agent_grants))
    when {
        grants == null -> InventoryNote(R.string.screen_inventory_grants_unknown)
        grants.isEmpty() -> InventoryNote(R.string.screen_inventory_grants_none)
        else -> {
            val labels = AgentGrant.entries.filter { it in grants }.map {
                stringResource(
                    when (it) {
                        AgentGrant.Read -> R.string.screen_inventory_grant_read
                        AgentGrant.Control -> R.string.screen_inventory_grant_control
                        AgentGrant.Observe -> R.string.screen_inventory_grant_observe
                        AgentGrant.Guide -> R.string.screen_inventory_grant_guide
                    },
                )
            }
            Text(labels.joinToString(" · "), style = ElementTheme.typography.fontBodyMdMedium)
            InventoryNote(R.string.screen_inventory_access_note)
        }
    }
}

@Composable
internal fun PlacementNotice(@StringRes message: Int, modifier: Modifier = Modifier) {
    Row(modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(CompoundIcons.Lock(), contentDescription = null, modifier = Modifier.size(18.dp))
        Text(stringResource(message), style = ElementTheme.typography.fontBodySmMedium)
    }
}

@Composable
internal fun InventoryRow(
    title: String,
    icon: ImageVector,
    detail: String? = null,
    accent: Boolean = false,
    @StringRes notice: Int? = null,
    onClick: () -> Unit,
) {
    val colors = ElementTheme.colors
    Surface(
        modifier = Modifier.fillMaxWidth(), onClick = onClick, shape = RoundedCornerShape(14.dp),
        color = if (accent) colors.bgSubtlePrimary else colors.bgCanvasDefault,
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(icon, contentDescription = null, tint = if (accent) colors.iconAccentPrimary else colors.textSecondary)
            Column(Modifier.weight(1f)) {
                Text(title, style = ElementTheme.typography.fontBodyLgMedium)
                if (detail != null) Text(detail, color = colors.textSecondary, style = ElementTheme.typography.fontBodySmRegular)
                if (notice != null) PlacementNotice(notice)
            }
            Icon(CompoundIcons.ChevronRight(), contentDescription = null, tint = colors.textSecondary)
        }
    }
    if (!accent) HorizontalDivider()
}

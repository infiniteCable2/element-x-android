/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.home.impl

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import io.element.android.libraries.designsystem.R as DesignSystemR
import io.element.android.compound.tokens.generated.CompoundIcons

enum class HomeNavigationBarItem(
    @StringRes
    val labelRes: Int,
) {
    Chats(
        labelRes = R.string.screen_home_tab_chats
    ),
    Spaces(
        labelRes = R.string.screen_home_tab_spaces
    ),
    Assistants(labelRes = R.string.screen_home_tab_assistants),
    Management(labelRes = R.string.screen_home_tab_management);

    @Composable
    fun icon(
        isSelected: Boolean,
    ) = when (this) {
        Chats -> if (isSelected) CompoundIcons.ChatSolid() else CompoundIcons.Chat()
        Assistants -> ImageVector.vectorResource(if (isSelected) DesignSystemR.drawable.ic_assistant_selected else DesignSystemR.drawable.ic_assistant)
        Management -> CompoundIcons.Admin()
        Spaces -> if (isSelected) CompoundIcons.SpaceSolid() else CompoundIcons.Space()
    }

    companion object {
        // Saved ordinals predate the assistant destination. Keep the visual order independent.
        val navigationOrder = listOf(Chats, Assistants, Management, Spaces)

        fun visibleItems(assistants: Boolean, management: Boolean) = navigationOrder.filter {
            when (it) {
                Assistants -> assistants
                Management -> assistants && management
                Chats, Spaces -> true
            }
        }

        fun from(index: Int): HomeNavigationBarItem {
            return entries.getOrElse(index) { Chats }
        }
    }
}

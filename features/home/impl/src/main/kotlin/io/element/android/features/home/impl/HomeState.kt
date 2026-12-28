/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2023-2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.home.impl

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import io.element.android.features.assistant.impl.ManagementSection
import io.element.android.features.home.impl.roomlist.RoomListState
import io.element.android.features.home.impl.spacefilters.SpaceFiltersState
import io.element.android.features.home.impl.spaces.HomeSpacesState
import io.element.android.libraries.designsystem.utils.snackbar.SnackbarMessage
import io.element.android.libraries.matrix.api.user.MatrixUser
import kotlinx.collections.immutable.ImmutableList

data class HomeState(
    /**
     * The current user of this session, in case of multiple accounts, will contains 3 items, with the
     * current user in the middle.
     */
    val currentUserAndNeighbors: ImmutableList<MatrixUser>,
    val showAvatarIndicator: Boolean,
    val showAppUpdateIndicator: Boolean,
    val hasNetworkConnection: Boolean,
    val currentHomeNavigationBarItem: HomeNavigationBarItem,
    val roomListState: RoomListState,
    val homeSpacesState: HomeSpacesState,
    val snackbarMessage: SnackbarMessage?,
    val canReportBug: Boolean,
    val showMultiAccountAnnouncement: Boolean,
    val totalUnreadCount: Long,
    val eventSink: (HomeEvent) -> Unit,
    val assistantEnabled: Boolean?,
    private val gatewayOffer: Set<ManagementSection>? = null,
    private val matrixOffer: Boolean? = null,
    val mainAssistant: io.element.android.libraries.preferences.api.store.AssistantChat? = null,
    val assistantUnreadCount: Long = 0,
) {
    val assistantVisible = assistantEnabled == true
    // A key setup hint alone never opens a management tab, even alongside a Matrix grant.
    val managementSections = gatewayOffer.orEmpty().takeIf { assistantVisible && it.any { section -> section != ManagementSection.Key } }.orEmpty()
    val matrixAccountsVisible = assistantVisible && matrixOffer == true
    val managementVisible = managementSections.isNotEmpty() || matrixAccountsVisible

    @Composable
    internal fun checkedForManagement(available: Set<ManagementSection>?, matrix: Boolean? = false): HomeState {
        val checked = withManagementAccess(available, matrix)
        if (checked.currentHomeNavigationBarItem != currentHomeNavigationBarItem) {
            SideEffect { eventSink(HomeEvent.SelectHomeNavigationBarItem(checked.currentHomeNavigationBarItem)) }
        }
        return checked
    }

    internal fun withManagementAccess(available: Set<ManagementSection>?, matrix: Boolean? = false): HomeState {
        val checked = copy(gatewayOffer = available, matrixOffer = matrix)
        // Keep only the navigation intent while checking. A completed denial falls back to Chats.
        val resolved = assistantEnabled == false || (assistantVisible && available != null && matrix != null)
        return if (resolved && checked.checkingManagement) {
            checked.copy(currentHomeNavigationBarItem = HomeNavigationBarItem.Chats)
        } else {
            checked
        }
    }

    internal val checkingManagement = currentHomeNavigationBarItem == HomeNavigationBarItem.Management && !managementVisible
    val isBackHandlerEnabled = currentHomeNavigationBarItem != HomeNavigationBarItem.Chats || roomListState.spaceFiltersState is SpaceFiltersState.Selected
    val displayRoomListFilters = currentHomeNavigationBarItem == HomeNavigationBarItem.Chats && roomListState.displayFilters
}

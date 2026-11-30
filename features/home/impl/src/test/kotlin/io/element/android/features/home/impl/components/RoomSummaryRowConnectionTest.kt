/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

@file:OptIn(ExperimentalTestApi::class)

package io.element.android.features.home.impl.components

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.home.api.RoomConnectionStatus
import io.element.android.features.home.api.RoomConnectionStatus.Connection
import io.element.android.features.home.impl.R
import io.element.android.features.home.impl.model.aRoomListRoomSummary
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.element.android.tests.testutils.setSafeContent
import org.junit.Test
import org.robolectric.annotation.GraphicsMode

class RoomSummaryRowConnectionTest : RobolectricTest() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `confirmed assistant is green while setup and failed calls have distinct dots`() = runAndroidComposeUiTest {
        val assistantState = mutableStateOf(Connection.Confirmed)
        var success = Color.Unspecified
        var critical = Color.Unspecified
        var neutral = Color.Unspecified
        setSafeContent {
            ElementTheme(applySystemBarsUpdate = false) {
                success = ElementTheme.colors.iconSuccessPrimary
                critical = ElementTheme.colors.iconCriticalPrimary
                neutral = ElementTheme.colors.iconSecondary
                RoomSummaryRow(
                    room = aRoomListRoomSummary(name = "Lumen"),
                    hideInviteAvatars = false,
                    isInviteSeen = false,
                    connections = RoomConnectionStatus(node = Connection.Connected, assistant = assistantState.value),
                    onClick = {},
                    eventSink = {},
                )
            }
        }
        val context = requireNotNull(activity)
        val assistant = context.getString(R.string.screen_roomlist_assistant)
        val node = context.getString(R.string.screen_roomlist_node)
        val confirmed = context.getString(R.string.a11y_roomlist_connection_confirmed, assistant)
        val connecting = context.getString(R.string.a11y_roomlist_connection_connecting, assistant)
        val disconnected = context.getString(R.string.a11y_roomlist_connection_disconnected, assistant)
        val nodeConnected = context.getString(R.string.a11y_roomlist_connection_connected, node)
        fun pixels(description: String) = onNodeWithContentDescription(description, useUnmergedTree = true).captureToImage().toPixelMap()

        assertThat(pixels(confirmed).containsColor(success)).isTrue()
        assertThat(pixels(nodeConnected).containsColor(success)).isTrue()

        runOnIdle { assistantState.value = Connection.Connecting }
        assertThat(pixels(connecting).containsColor(neutral)).isTrue()

        runOnIdle { assistantState.value = Connection.Disconnected }
        assertThat(pixels(disconnected).containsColor(critical)).isTrue()
        assertThat(pixels(nodeConnected).containsColor(success)).isTrue()
    }

    private fun PixelMap.containsColor(color: Color): Boolean =
        (0 until height).any { y -> (0 until width).any { x -> this[x, y].toArgb() == color.toArgb() } }
}

/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.callnative.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.ElementCallConnection
import io.element.android.call.api.ElementCallData
import io.element.android.call.api.ElementCallSnapshot
import io.element.android.call.api.rtc.MatrixRtcCallIntent
import io.element.android.call.api.rtc.MatrixRtcConnectionState
import io.element.android.call.api.rtc.MatrixRtcTile
import io.element.android.call.api.rtc.MatrixRtcTileId
import io.element.android.call.api.rtc.MatrixRtcTileKind
import io.element.android.call.api.rtc.MatrixRtcTileRef
import io.element.android.call.api.rtc.MatrixRtcTileRoster
import io.element.android.call.api.rtc.id.RoomId
import io.element.android.call.api.rtc.id.UserId
import io.element.android.call.test.FakeElementCallController
import io.element.android.features.call.api.CallAvatarViewport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NativeVideoViewportTest {
    @Test
    fun verifiedTileBeforeFirstFrameRotationAndHide() = runTest {
        val history = mutableListOf<Pair<Int, Int>>()
        val controller = FakeElementCallController()
        val tile = tile("m", "@assistant:example.org", "DEVICE")
        val call = ElementCallSnapshot(
            callData = ElementCallData(RoomId("!call:example.org"), MatrixRtcCallIntent.VIDEO, true, true),
            connection = ElementCallConnection.Connected,
            roster = roster(tile),
            isCameraPermissionGranted = true,
            isCameraEnabled = true,
        )
        val observer = NativeVideoViewport(controller, object : CallAvatarViewport {
            override val tileId = "@assistant:example.org:DEVICE:0"
            override fun layout(width: Int, height: Int) {
                history.add(width to height)
            }
            override fun close() = Unit
        })
        backgroundScope.launch { observer.follow() }
        controller.state.value = call.copy(roster = roster(tile.copy(deviceId = "OTHER")))
        observer.layout("m", 1080, 2340)
        runCurrent()
        assertThat(history).isEmpty()
        controller.state.value = call
        runCurrent()
        observer.layout("m", 0, 0)
        advanceTimeBy(100)
        observer.layout("m", 2340, 1080)
        runCurrent()
        controller.state.value = call.copy(roster = roster(tile.copy(hasVideo = true)))
        runCurrent()
        controller.state.value = call.copy(isCameraEnabled = false)
        advanceTimeBy(301)
        assertThat(history).containsExactly(1080 to 2340, 2340 to 1080, 0 to 0).inOrder()
    }

    private fun roster(value: MatrixRtcTile) = MatrixRtcTileRoster(
        listOf(MatrixRtcTileRef(value.id, value.userId, false)),
        mapOf(value.id to value),
    )

    private fun tile(member: String, user: String, device: String) = MatrixRtcTile(
        id = MatrixRtcTileId(member, MatrixRtcTileKind.PERSON),
        userId = UserId(user),
        deviceId = device,
        isHero = false,
        hasVideo = false,
        isMicrophoneMuted = false,
        isSpeaking = false,
        handRaisedAtMs = null,
        handRaisedPosition = null,
        connection = MatrixRtcConnectionState.CONNECTED,
        unableToDecrypt = null,
    )
}

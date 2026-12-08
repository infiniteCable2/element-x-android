/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.api

/** Local native operator proof for one explicitly selected Matrix account, room and verified device. */
interface OpenClawOperatorIdentities {
    fun forPeer(sessionId: String, roomId: String, userId: String, deviceId: String): OpenClawDeviceIdentityStore
}

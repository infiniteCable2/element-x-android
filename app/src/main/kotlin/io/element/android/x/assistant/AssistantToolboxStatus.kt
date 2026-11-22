/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

internal data class AssistantToolboxStatus(
    val pairing: Pairing = Pairing.Loading,
    val connection: Connection = Connection.Idle,
    val lastFailure: Failure? = null,
) {
    enum class Pairing { Loading, Missing, Saved, Unavailable }
    enum class Connection { Idle, Connecting, Connected }
    enum class Failure { Rejected, TimedOut, Unavailable }
}

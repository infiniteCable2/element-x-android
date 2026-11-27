/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import io.element.android.features.androidtoolbox.api.AndroidAppLaunch
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolResult

/** A cross-channel link cannot acquire a voice call's UI or a local charging-stop confirmation. */
object StandaloneAndroidToolLauncher : AndroidToolLauncher {
    private val readCommands = setOf(
        "device.status",
        AndroidToolCapabilities.NETWORK_DEVICE_READ,
        AndroidToolCapabilities.NETWORK_DEVICE_READ_V2,
        AndroidToolCapabilities.NETWORK_DEVICE_HISTORY,
    )
    private const val LOCATION = "location.get"
    val advertisedCommands = readCommands + LOCATION

    internal fun allowsRead(command: String) = command in readCommands

    internal fun unavailable(command: String): AndroidToolResult.Failure = if (command == LOCATION) {
        AndroidToolResult.Failure(AndroidToolResult.Reason.PERMISSION_REQUIRED, "Background location is unavailable. Open an assistant call to read location.")
    } else {
        AndroidToolResult.Failure(AndroidToolResult.Reason.DEVICE_INACTIVE, "This action requires the assistant to be visible.")
    }

    override fun isInteractive() = false
    override fun isAppAvailable(packageName: String) = false
    override fun submit(action: AndroidAppLaunch) = unavailable("")
}

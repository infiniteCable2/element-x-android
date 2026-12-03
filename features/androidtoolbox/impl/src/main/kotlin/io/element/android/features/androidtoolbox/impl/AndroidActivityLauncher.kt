/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.features.androidtoolbox.api.AndroidAppLaunch
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolLauncherFactory
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.libraries.di.annotations.ApplicationContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@ContributesBinding(AppScope::class)
class DefaultAndroidToolLauncherFactory(@ApplicationContext private val context: Context) : AndroidToolLauncherFactory {
    override fun create(isVisible: () -> Boolean): AndroidToolLauncher = AndroidActivityLauncher(context, isVisible = isVisible)

    override fun createLockscreenNavigation(isVisible: () -> Boolean): AndroidToolLauncher =
        AndroidActivityLauncher(context, lockscreenNavigationOnly = true, isVisible = isVisible)
}

internal class AndroidActivityLauncher(
    private val context: Context,
    private val lockscreenNavigationOnly: Boolean = false,
    private val isVisible: () -> Boolean,
) : AndroidToolLauncher {
    override fun isInteractive() = interactionBlocked() == null

    override fun interactionFailure() = interactionBlocked() ?: super.interactionFailure()

    private fun interactionBlocked(): AndroidToolResult.Failure? {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        return when {
            keyguard == null || power == null -> inactive("Android could not check whether the phone is available for this action.")
            !lockscreenNavigationOnly && keyguard.isDeviceLocked -> inactive("Unlock the phone to perform this Android action.")
            !lockscreenNavigationOnly && (!power.isInteractive || keyguard.isKeyguardLocked) ->
                inactive("Wake the phone and bring an Android window into view to perform this action.")
            !isVisible() -> inactive("Open Element or the local assistant on the phone to perform this action.")
            else -> null
        }
    }

    private fun inactive(message: String) = AndroidToolResult.Failure(AndroidToolResult.Reason.DEVICE_INACTIVE, message)

    override fun isAppAvailable(packageName: String): Boolean = try {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        info.enabled && (info.flags and ApplicationInfo.FLAG_SUSPENDED) == 0
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    override fun submit(action: AndroidAppLaunch): AndroidToolResult {
        interactionBlocked()?.let { return it }
        val uri = Uri.parse(action.uri)
        if (lockscreenNavigationOnly && (action.packageName != MAPS_PACKAGE || uri.scheme != "https" || uri.encodedAuthority != "www.google.com" ||
                uri.encodedPath != "/maps/dir/" || uri.getQueryParameters("dir_action") != listOf("navigate"))
        ) return AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AUTHORIZED, "Only Google Maps navigation is allowed in this session.")
        val intent = Intent(Intent.ACTION_VIEW, uri).setPackage(action.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            if (intent.resolveActivity(context.packageManager) == null) {
                return AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AVAILABLE, "No installed app can handle this action.")
            }
            if (!isInteractive()) return AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AUTHORIZED, "The assistant handoff was revoked.")
            context.startActivity(intent)
            // startActivity is a handoff, not proof of navigation, playback or completion inside another app.
            AndroidToolResult.Success(buildJsonObject {
                put("status", "submitted")
                put("package", action.packageName)
            })
        } catch (_: ActivityNotFoundException) {
            AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AVAILABLE, "The target app is unavailable.")
        } catch (_: SecurityException) {
            AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AUTHORIZED, "Android refused this app launch.")
        }
    }

    override fun submitIntent(intent: Intent, selectedPackage: String?): AndroidToolResult {
        if (lockscreenNavigationOnly) {
            return AndroidToolResult.Failure(AndroidToolResult.Reason.DEVICE_INACTIVE, "The assistant must be visible and unlocked.")
        }
        interactionBlocked()?.let { return it }
        check(intent.component == null && intent.`package` == null && intent.selector == null && intent.clipData == null)
        val requested = Intent(intent).setPackage(selectedPackage).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            if (requested.resolveActivity(context.packageManager) == null) return unsupportedIntent()
            interactionBlocked()?.let { return it }
            context.startActivity(requested)
            AndroidToolResult.Success(buildJsonObject { put("status", "submitted") })
        } catch (_: ActivityNotFoundException) {
            unsupportedIntent()
        } catch (_: SecurityException) {
            AndroidToolResult.Failure(AndroidToolResult.Reason.PERMISSION_REQUIRED, "Android refused the handoff to the requested activity.")
        }
    }

    private fun unsupportedIntent() = AndroidToolResult.Failure(
        AndroidToolResult.Reason.UNSUPPORTED, "No allowed app handles this Android action.",
    )
}

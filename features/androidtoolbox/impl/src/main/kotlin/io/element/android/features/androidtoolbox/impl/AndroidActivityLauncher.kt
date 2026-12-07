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

    override fun createForAppHandoff(isAuthorised: () -> Boolean): AndroidToolLauncher =
        AndroidActivityLauncher(context, authoriseHandoff = isAuthorised, isVisible = { false })
}

internal class AndroidActivityLauncher(
    private val context: Context,
    private val authoriseHandoff: (() -> Boolean)? = null,
    private val isVisible: () -> Boolean,
) : AndroidToolLauncher {
    override fun isInteractive() = interactionBlocked() == null

    override fun interactionFailure() = interactionBlocked() ?: super.interactionFailure()

    private fun interactionBlocked(): AndroidToolResult.Failure? {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        return when {
            keyguard == null || power == null -> inactive("Android could not check whether the phone is available for this action.")
            keyguard.isDeviceLocked -> inactive("Unlock the phone to perform this Android action.")
            !power.isInteractive || keyguard.isKeyguardLocked ->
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

    // A validated app handoff is an ordinary request to Android. The platform controls whether the Activity becomes visible.
    private fun submissionFailure(): AndroidToolResult.Failure? = when {
        authoriseHandoff == null -> interactionBlocked()
        authoriseHandoff() -> null
        else -> AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AUTHORIZED, "The Node invocation is no longer authorized.")
    }

    override fun submit(action: AndroidAppLaunch): AndroidToolResult {
        submissionFailure()?.let { return it }
        val uri = Uri.parse(action.uri)
        val intent = Intent(Intent.ACTION_VIEW, uri).setPackage(action.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            if (intent.resolveActivity(context.packageManager) == null) {
                return AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AVAILABLE, "No installed app can handle this action.")
            }
            if (submissionFailure() != null) {
                return AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AUTHORIZED, "The app handoff was revoked.")
            }
            context.startActivity(intent)
            // startActivity is a handoff, not proof of navigation, playback or completion inside another app.
            AndroidToolResult.Success(buildJsonObject {
                put("status", "submitted")
                put("package", action.packageName)
            })
        } catch (_: ActivityNotFoundException) {
            AndroidToolResult.Failure(AndroidToolResult.Reason.NOT_AVAILABLE, "The target app is unavailable.")
        } catch (_: SecurityException) {
            launchDenied(AndroidToolResult.Reason.NOT_AUTHORIZED)
        }
    }

    override fun submitIntent(intent: Intent, selectedPackage: String?): AndroidToolResult {
        if (authoriseHandoff != null && selectedPackage.isNullOrBlank()) return unsupportedIntent()
        submissionFailure()?.let { return it }
        check(intent.component == null && intent.`package` == null && intent.selector == null && intent.clipData == null)
        val requested = Intent(intent).setPackage(selectedPackage).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            if (requested.resolveActivity(context.packageManager) == null) return unsupportedIntent()
            submissionFailure()?.let { return it }
            context.startActivity(requested)
            AndroidToolResult.Success(buildJsonObject { put("status", "submitted") })
        } catch (_: ActivityNotFoundException) {
            unsupportedIntent()
        } catch (_: SecurityException) {
            launchDenied(AndroidToolResult.Reason.PERMISSION_REQUIRED)
        }
    }

    private fun launchDenied(reason: AndroidToolResult.Reason) = AndroidToolResult.Failure(
        if (authoriseHandoff != null) AndroidToolResult.Reason.ACTIVITY_START_DENIED else reason,
        "Android refused the handoff to the requested activity.",
    )

    private fun unsupportedIntent() = AndroidToolResult.Failure(
        AndroidToolResult.Reason.UNSUPPORTED, "No allowed app handles this Android action.",
    )
}

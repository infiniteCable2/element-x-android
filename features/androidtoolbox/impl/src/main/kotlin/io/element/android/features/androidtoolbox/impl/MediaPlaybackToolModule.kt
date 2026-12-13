/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.service.notification.NotificationListenerService
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.libraries.di.annotations.ApplicationContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A dedicated Android grant for media sessions. No notification callbacks are used. */
class ToolboxMediaSessionAccess : NotificationListenerService()

@Inject
class ToolboxMediaSessions(@ApplicationContext private val context: Context) {
    private val component get() = ComponentName(context, ToolboxMediaSessionAccess::class.java)

    fun hasAccess(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 &&
        context.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(component) == true

    private fun sessions(): List<MediaController> = if (hasAccess()) {
        context.getSystemService(MediaSessionManager::class.java)?.getActiveSessions(component).orEmpty()
    } else emptyList()

    internal fun session(packageName: String): MediaController? = sessions().firstOrNull { it.packageName == packageName }
    internal fun activePackages(): Set<String> = sessions().mapTo(mutableSetOf()) { it.packageName }

    @Suppress("DEPRECATION")
    fun candidates(): List<AndroidToolTarget> = try {
        val names = sessions().map { it.packageName }.toMutableSet()
        try {
            if (context.packageManager.getApplicationInfo(SPOTIFY_PACKAGE, 0).enabled) names.add(SPOTIFY_PACKAGE)
        } catch (_: PackageManager.NameNotFoundException) { }
        names.map { name ->
            val label = try {
                val application = context.packageManager.getApplicationInfo(name, 0)
                application.loadLabel(context.packageManager).toString()
            } catch (_: PackageManager.NameNotFoundException) { name }
            AndroidToolTarget(name, label)
        }.sortedBy(AndroidToolTarget::label)
    } catch (_: SecurityException) {
        emptyList()
    }
}

@ContributesIntoSet(AppScope::class)
class MediaPlaybackToolModule @Inject constructor(private val sessions: ToolboxMediaSessions, private val targets: AndroidToolTargets) : AndroidToolModule {
    override val capability = AndroidToolCapabilities.MEDIA
    override val definitions = listOf(
        "status" to R.string.screen_assistant_toolbox_media_status,
        "play" to R.string.screen_assistant_toolbox_media_play,
        "pause" to R.string.screen_assistant_toolbox_media_pause,
        "next" to R.string.screen_tool_activity_media_playback_next,
        "previous" to R.string.screen_tool_activity_media_playback_previous,
    ).map { (action, label) ->
        val description = if (action == "status") "Media state" else "Request $action"
        AndroidToolDefinition(
            "media.playback.$action", description, parameterSchema(mapOf("app" to appAliasSchema)),
            requiresForeground = false, requiresTargetApp = true, activityLabel = label,
        )
    }
    override fun isAvailable(launcher: AndroidToolLauncher) = true

    override suspend fun execute(command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>): AndroidToolResult {
        val alias = params.appAlias()
        if (params.keys.any { it != "app" } || "app" in params && alias == null) return invalidToolParameters()
        val chat = targets.selectedChat() ?: return unavailableToolConsent()
        if (grants().isEmpty()) return unavailableToolConsent()
        return try {
            if (!sessions.hasAccess()) return permission()
            val choice = chat.chooseToolApp(capability, command, alias, sessions.activePackages())
            if (choice is AppChoice.Denied) return choice.error
            val app = (choice as AppChoice.Selected).app
            val controller = sessions.session(app.packageName)
                ?: return failure(AndroidToolResult.Reason.NOT_AVAILABLE, "The selected app has no active media session.")
            val state = controller.playbackState ?: return failure(AndroidToolResult.Reason.NOT_AVAILABLE, "The media session has no playback state.")
            if (command == "media.playback.status") {
                val meta = if (app.packageName == SPOTIFY_PACKAGE) null else controller.metadata
                AndroidToolResult.Success(buildJsonObject {
                    put("source", "android_media_session")
                    put("observedAtMs", System.currentTimeMillis())
                    put("state", when (state.state) {
                        PlaybackState.STATE_PLAYING -> "playing"
                        PlaybackState.STATE_PAUSED -> "paused"
                        PlaybackState.STATE_STOPPED -> "stopped"
                        PlaybackState.STATE_BUFFERING -> "buffering"
                        else -> "unknown"
                    })
                    meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.take(240)?.let { put("title", it) }
                    meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.take(240)?.let { put("artist", it) }
                }) {
                    val current = targets.selectedChat()
                    sessions.hasAccess() && current?.hasSameTargetAs(chat) == true &&
                        current.chooseToolApp(capability, command, alias, sessions.activePackages()) == choice
                }
            } else {
                val action = when (command) {
                    "media.playback.play" -> PlaybackState.ACTION_PLAY
                    "media.playback.pause" -> PlaybackState.ACTION_PAUSE
                    "media.playback.next" -> PlaybackState.ACTION_SKIP_TO_NEXT
                    "media.playback.previous" -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    else -> return invalidToolParameters()
                }
                if ((state.actions and action) == 0L) return failure(AndroidToolResult.Reason.UNSUPPORTED, "The selected media session does not support this action.")
                val current = targets.selectedChat()
                if (grants().isEmpty() || current?.hasSameTargetAs(chat) != true ||
                    current.chooseToolApp(capability, command, alias, sessions.activePackages()) != choice
                ) return unavailableToolConsent()
                if (!sessions.hasAccess()) return permission()
                when (action) {
                    PlaybackState.ACTION_PLAY -> controller.transportControls.play()
                    PlaybackState.ACTION_PAUSE -> controller.transportControls.pause()
                    PlaybackState.ACTION_SKIP_TO_NEXT -> controller.transportControls.skipToNext()
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS -> controller.transportControls.skipToPrevious()
                }
                AndroidToolResult.Success(buildJsonObject { put("status", "submitted") })
            }
        } catch (_: SecurityException) {
            permission()
        }
    }

    private fun permission() = failure(AndroidToolResult.Reason.PERMISSION_REQUIRED, "Allow Element's media-session access in Android.")
}

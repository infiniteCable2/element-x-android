/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.content.Intent
import android.net.Uri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@ContributesIntoSet(AppScope::class)
class SpotifyItemToolModule @Inject constructor(private val targets: AndroidToolTargets) : AndroidToolModule {
    override val capability = AndroidToolCapabilities.MEDIA
    override val definitions = listOf(AndroidToolDefinition(
        "media.item.open", "Spotify handoff",
        parameterSchema(mapOf("app" to appAliasSchema, "uri" to buildJsonObject { put("type", "string"); put("maxLength", 256) }), "uri"),
        requiresTargetApp = true,
        supportsAppHandoff = true,
        activityLabel = R.string.screen_tool_activity_media_item_open,
    ))
    override fun isAvailable(launcher: AndroidToolLauncher) = launcher.isAppAvailable(SPOTIFY_PACKAGE)

    override suspend fun execute(command: String, params: JsonObject, launcher: AndroidToolLauncher, grants: suspend () -> Set<String>): AndroidToolResult {
        val alias = params.appAlias()
        if (params.keys.any { it != "app" && it != "uri" } || "app" in params && alias == null) return invalidToolParameters()
        val uri = (params["uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::spotifyItemUri) ?: return invalidToolParameters()
        val chat = targets.selectedChat() ?: return unavailableToolConsent()
        val choice = chat.chooseToolApp(capability, command, alias, setOf(SPOTIFY_PACKAGE))
        if (choice is AppChoice.Denied) return choice.error
        if (grants().isEmpty()) return unavailableToolConsent()
        val current = targets.selectedChat()
        if (current?.hasSameTargetAs(chat) != true || current.chooseToolApp(capability, command, alias, setOf(SPOTIFY_PACKAGE)) != choice) {
            return unavailableToolConsent()
        }
        return launcher.submitIntent(Intent(Intent.ACTION_VIEW, Uri.parse(uri)), SPOTIFY_PACKAGE)
    }
}

const val SPOTIFY_PACKAGE = "com.spotify.music"

private val nativeItem = Regex("spotify:(track|playlist):([A-Za-z0-9]{22})")
private val webItem = Regex("https://open\\.spotify\\.com/(?:intl-[a-z]{2}/)?(track|playlist)/([A-Za-z0-9]{22})(?:\\?si=[A-Za-z0-9_-]{1,64})?")

internal fun spotifyItemUri(input: String): String? {
    val match = nativeItem.matchEntire(input) ?: webItem.matchEntire(input) ?: return null
    return "spotify:${match.groupValues[1]}:${match.groupValues[2]}"
}

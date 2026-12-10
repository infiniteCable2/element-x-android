// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import io.element.android.libraries.matrix.api.media.OrderedMessagePart
import io.element.android.libraries.mediaupload.api.MediaOptimizationConfigProvider
import io.element.android.libraries.mediaupload.api.MediaSender
import io.element.android.libraries.mediaupload.api.MediaUploadInfo
import io.element.android.libraries.preferences.api.store.OrderedInputSupport

internal suspend fun CaptureDraft.deliver(
    route: OrderedInputSupport.Route,
    sender: MediaSender,
    optimization: MediaOptimizationConfigProvider,
    sendText: suspend (String) -> Unit,
) {
    val items = parts.value
    if (items.isEmpty()) return
    suspend fun prepare(part: CapturePart): MediaUploadInfo {
        val media = sender.preProcessMedia(uri(part), requireNotNull(part.mime), optimization.get()).getOrThrow()
        if (!part.voice) return media
        require(media is MediaUploadInfo.Audio)
        return MediaUploadInfo.VoiceMessage(media.file, media.audioInfo, part.waveform)
    }
    if (items.all { it.text != null }) {
        sendOnce(items.mapTo(mutableSetOf()) { it.id }) {
            sendText(items.joinToString("\n\n") { requireNotNull(it.text) })
        }
    } else if (items.size == 1 || route == OrderedInputSupport.Route.OrdinaryChat) {
        for (part in items) {
            val media = if (part.text == null) prepare(part) else null
            sendOnce(setOf(part.id)) {
                if (part.text != null) sendText(part.text)
                else sender.sendPreProcessedMedia(requireNotNull(media), null, null, null).getOrThrow()
            }
        }
    } else {
        check(route == OrderedInputSupport.Route.VerifiedAssistant)
        val media = mutableListOf<MediaUploadInfo>()
        val ordered = items.map { part ->
            if (part.text != null) OrderedMessagePart.Text(part.text)
            else OrderedMessagePart.Media(media.size).also { media.add(prepare(part)) }
        }
        val fallback = items.joinToString("\n") { it.text ?: it.displayName ?: requireNotNull(it.mime) }
        sendOnce(items.mapTo(mutableSetOf()) { it.id }) {
            sender.sendGallery(media, fallback, null, null, ordered).getOrThrow()
        }
    }
}

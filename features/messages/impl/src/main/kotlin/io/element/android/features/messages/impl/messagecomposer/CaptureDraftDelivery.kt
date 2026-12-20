// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import io.element.android.libraries.androidutils.file.OutgoingFiles
import io.element.android.libraries.matrix.api.core.EventId
import io.element.android.libraries.matrix.api.media.OrderedMessagePart
import io.element.android.libraries.mediaupload.api.MediaOptimizationConfigProvider
import io.element.android.libraries.mediaupload.api.MediaSender
import io.element.android.libraries.mediaupload.api.MediaUploadInfo
import io.element.android.libraries.preferences.api.store.OrderedInputSupport
import io.element.android.libraries.preferences.api.store.VideoCompressionPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal suspend fun CaptureDraft.deliver(
    route: OrderedInputSupport.Route,
    sender: MediaSender,
    optimization: MediaOptimizationConfigProvider,
    outgoingFiles: OutgoingFiles,
    reply: EventId? = null,
    sendText: suspend (String) -> Unit,
) {
    val items = parts.value
    if (items.isEmpty()) return
    val directory = outgoingFiles.newDirectory()
    var cancelled = false
    suspend fun prepare(part: CapturePart): MediaUploadInfo {
        val defaults = optimization.get()
        val config = defaults.copy(
            compressImages = part.compressImages ?: (defaults.compressImages && !part.sendAsFile),
            videoCompressionPreset = part.videoPreset?.let(VideoCompressionPreset::valueOf)
                ?: if (part.sendAsFile) VideoCompressionPreset.HIGH else defaults.videoCompressionPreset,
        )
        val media = sender.preProcessMedia(uri(part), requireNotNull(part.mime), directory.newChild(), config).getOrThrow()
        val name = part.displayName?.substringAfterLast('/')?.substringAfterLast('\\')?.filterNot(Char::isISOControl)?.take(160)
        val file = if (!name.isNullOrBlank() && name != "." && name != ".." && media.file.name != name) {
            withContext(Dispatchers.IO) {
                directory.newChild().newFileNamed(name).also { named ->
                    check(media.file.renameTo(named))
                }
            }
        } else media.file
        return when (media) {
            is MediaUploadInfo.Audio -> if (part.voice) MediaUploadInfo.VoiceMessage(file, media.audioInfo, part.waveform, part.caption)
                else media.copy(file = file, caption = part.caption)
            is MediaUploadInfo.VoiceMessage -> media.copy(file = file, caption = part.caption)
            is MediaUploadInfo.Image -> media.copy(file = file, caption = part.caption)
            is MediaUploadInfo.Video -> media.copy(file = file, caption = part.caption, isVideoNote = part.isVideoNote)
            is MediaUploadInfo.AnyFile -> media.copy(file = file, caption = part.caption)
        }
    }
    try {
        if (items.all { it.text != null }) {
            sendOnce(items.mapTo(mutableSetOf()) { it.id }) {
                sendText(items.joinToString("\n\n") { requireNotNull(it.text) })
            }
        } else if (items.size == 1 || route == OrderedInputSupport.Route.OrdinaryChat) {
            for (part in items) {
                val media = if (part.text == null) prepare(part) else null
                sendOnce(setOf(part.id)) {
                    if (part.text != null) sendText(part.text)
                    else sender.sendPreProcessedMedia(requireNotNull(media), part.caption, null, reply).getOrThrow()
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
                sender.sendGallery(media, fallback, null, reply, ordered).getOrThrow()
            }
        }
    } catch (failure: CancellationException) {
        // Rust may still need the directory. Leave it to the startup sweep.
        cancelled = true
        throw failure
    } finally {
        if (!cancelled) withContext(NonCancellable + Dispatchers.IO) { directory.delete() }
    }
}

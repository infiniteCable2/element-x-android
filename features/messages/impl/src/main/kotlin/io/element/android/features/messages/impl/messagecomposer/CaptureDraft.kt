// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import android.net.Uri
import android.util.AtomicFile
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.libraries.di.RoomScope
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.room.JoinedRoom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import android.content.Context
import android.content.ContentResolver
import io.element.android.features.messages.impl.attachments.Attachment
import io.element.android.libraries.mediaviewer.api.local.LocalMedia
import io.element.android.libraries.mediaupload.api.MediaOptimizationConfig
import io.element.android.libraries.di.annotations.ApplicationContext

data class DraftMediaEdit(val id: String, val media: LocalMedia, val caption: String?, val config: MediaOptimizationConfig)

@Serializable
data class CapturePart(
    val id: String,
    val text: String? = null,
    val mime: String? = null,
    val displayName: String? = null,
    val caption: String? = null,
    val sendAsFile: Boolean = false,
    val compressImages: Boolean? = null,
    val videoPreset: String? = null,
    val voice: Boolean = false,
    val isVideoNote: Boolean = false,
    val durationMs: Long = 0,
    val waveform: List<Float> = emptyList(),
)

@SingleIn(RoomScope::class)
@Inject
class CaptureDrafts(
    private val client: MatrixClient,
    private val room: JoinedRoom,
    @ApplicationContext private val context: Context,
) {
    private val drafts = mutableMapOf<String, CaptureDraft>()

    @Synchronized
    internal fun forThread(thread: String?): CaptureDraft {
        val scope = room.roomId.value + "\u0000" + thread.orEmpty()
        return drafts.getOrPut(scope) {
            val name = UUID.nameUUIDFromBytes(scope.toByteArray()).toString()
            CaptureDraft(File(client.sessionPaths.fileDirectory, "composer-drafts/" + name), context.contentResolver)
        }
    }
}

internal class CaptureDraft(private val dir: File, private val resolver: ContentResolver) {
    val parts = MutableStateFlow<List<CapturePart>>(emptyList())
    val busy = MutableStateFlow(false)
    val uncertainParts = MutableStateFlow<Set<String>>(emptySet())
    private val lock = Mutex()
    private var loaded = false

    suspend fun load() = lock.withLock {
        if (!loaded) withContext(Dispatchers.IO) {
            if (!dir.exists()) {
                loaded = true
                return@withContext
            }
            val metadata = AtomicFile(File(dir, "draft.json"))
            parts.value = try {
                Json.decodeFromString<List<CapturePart>>(metadata.readFully().decodeToString())
            } catch (_: java.io.FileNotFoundException) {
                emptyList()
            }
            val pending = try {
                Json.decodeFromString<Set<String>>(AtomicFile(File(dir, "sending.json")).readFully().decodeToString())
            } catch (_: java.io.FileNotFoundException) {
                emptySet()
            }
            uncertainParts.value = pending.intersect(parts.value.mapTo(mutableSetOf()) { it.id })
            loaded = true
        }
    }

    suspend fun append(text: String, mime: String, duration: Long, waveform: List<Float>?, isVideoNote: Boolean = false, copy: (File) -> Unit) {
        load()
        lock.withLock {
            withContext(Dispatchers.IO) {
                val before = parts.value
                require(before.size + (if (text.isBlank()) 1 else 2) <= 32 && before.count { it.mime != null } < 16)
                val part = CapturePart(UUID.randomUUID().toString(), mime = mime, durationMs = duration, isVideoNote = isVideoNote, voice = waveform != null, waveform = waveform.orEmpty())
                check(dir.isDirectory || dir.mkdirs())
                val media = file(part)
                try {
                    copy(media)
                    check(media.length() > 0)
                    val lead = if (text.isBlank()) emptyList() else listOf(CapturePart(UUID.randomUUID().toString(), text = text))
                    save(before + lead + part)
                } catch (error: Throwable) {
                    media.delete()
                    throw error
                }
            }
        }
    }

    suspend fun appendFiles(text: String, media: List<Attachment.Media>): String {
        load()
        return lock.withLock {
            withContext(Dispatchers.IO) {
                val before = parts.value
                val additions = mutableListOf<CapturePart>()
                if (text.isNotBlank()) additions += CapturePart(UUID.randomUUID().toString(), text = text)
                require(media.isNotEmpty() && before.size + additions.size + media.size <= 32)
                require(before.count { it.mime != null } + media.size <= 16)
                check(dir.isDirectory || dir.mkdirs())
                try {
                    for (attachment in media) {
                        val uri = attachment.localMedia.uri
                        require(uri.scheme == ContentResolver.SCHEME_CONTENT || uri.scheme == ContentResolver.SCHEME_FILE)
                        val part = CapturePart(
                            id = UUID.randomUUID().toString(),
                            mime = attachment.localMedia.info.mimeType,
                            displayName = attachment.localMedia.info.filename,
                            sendAsFile = attachment.sendAsFile,
                        )
                        additions += part
                        requireNotNull(resolver.openInputStream(uri)).use { input ->
                            file(part).outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                    save(before + additions)
                    additions.first { it.mime != null }.id
                } catch (error: Throwable) {
                    additions.filter { it.mime != null }.forEach { file(it).delete() }
                    throw error
                }
            }
        }
    }

    suspend fun updateMedia(edits: List<DraftMediaEdit>) {
        load()
        lock.withLock {
            withContext(Dispatchers.IO) {
                check(!busy.value && uncertainParts.value.isEmpty())
                val changes = edits.associateBy { it.id }
                require(changes.size == edits.size && parts.value.map { it.id }.containsAll(changes.keys))
                val created = mutableListOf<File>()
                val obsolete = mutableListOf<File>()
                try {
                    val updated = parts.value.map { old ->
                        val edit = changes[old.id] ?: return@map old
                        val replace = uri(old) != edit.media.uri
                        val next = old.copy(
                            id = if (replace) UUID.randomUUID().toString() else old.id,
                            displayName = if (replace) edit.media.info.filename else old.displayName,
                            mime = edit.media.info.mimeType,
                            caption = edit.caption?.takeIf { it.isNotBlank() },
                            compressImages = edit.config.compressImages,
                            videoPreset = edit.config.videoCompressionPreset.name,
                        )
                        if (replace) {
                            created += file(next)
                            requireNotNull(resolver.openInputStream(edit.media.uri)).use { input ->
                                file(next).outputStream().use { output -> input.copyTo(output) }
                            }
                            obsolete += file(old)
                        }
                        next
                    }
                    save(updated)
                } catch (error: Throwable) {
                    created.forEach { it.delete() }
                    throw error
                }
                obsolete.forEach { it.delete() }
            }
        }
    }

    // The SDK owns the transaction and its network retries. Reopening an interrupted draft must never enqueue it again.
    suspend fun sendOnce(ids: Set<String>, send: suspend () -> Unit) {
        persistUncertain(ids)
        send()
        removeAll(ids)
        persistUncertain(emptySet())
    }

    suspend fun resolveInterrupted(alreadySent: Boolean) {
        val ids = uncertainParts.value
        if (alreadySent) removeAll(ids)
        persistUncertain(emptySet())
    }

    private suspend fun persistUncertain(ids: Set<String>) = lock.withLock {
        withContext(Dispatchers.IO) {
            val atomic = AtomicFile(File(dir, "sending.json"))
            if (ids.isEmpty()) atomic.delete() else {
                check(uncertainParts.value.isEmpty())
                writeAtomically(atomic, Json.encodeToString(ids))
            }
            uncertainParts.value = ids
        }
    }

    suspend fun remove(id: String) = removeAll(setOf(id))

    suspend fun removeAll(ids: Set<String>) = lock.withLock {
        withContext(Dispatchers.IO) {
            val removed = parts.value.filter { it.id in ids }
            save(parts.value.filterNot { it.id in ids })
            removed.filter { it.mime != null }.forEach { file(it).delete() }
        }
    }

    suspend fun appendText(text: String) = lock.withLock {
        if (text.isNotBlank()) withContext(Dispatchers.IO) {
            require(parts.value.size < 32)
            save(parts.value + CapturePart(UUID.randomUUID().toString(), text = text))
        }
    }

    fun file(part: CapturePart): File = File(dir, UUID.fromString(part.id).toString())
    fun uri(part: CapturePart): Uri = Uri.fromFile(file(part))

    private fun save(items: List<CapturePart>) {
        writeAtomically(AtomicFile(File(dir, "draft.json")), Json.encodeToString(items))
        parts.value = items
    }

    private fun writeAtomically(atomic: AtomicFile, json: String) {
        val out = atomic.startWrite()
        try {
            out.write(json.encodeToByteArray())
            atomic.finishWrite(out)
        } catch (e: Throwable) {
            atomic.failWrite(out)
            throw e
        }
    }
}

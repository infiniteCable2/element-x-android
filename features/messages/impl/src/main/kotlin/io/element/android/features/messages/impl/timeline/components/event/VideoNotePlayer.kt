// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.components.event

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.element.android.features.messages.impl.timeline.model.event.TranscriptMedia
import io.element.android.libraries.matrix.api.media.MatrixMediaLoader
import io.element.android.libraries.matrix.api.media.MediaFile
import io.element.android.libraries.matrix.api.media.MediaSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

internal val LocalVideoNotes = staticCompositionLocalOf<VideoNotePlayer?> { null }

internal data class NoteId(val event: Any?, val source: MediaSource, val index: Int = 0)

internal object PreviewPolicy {
    fun allowed(size: Long?, unmetered: Boolean, motion: Boolean, visible: Boolean) =
        visible && motion && unmetered && size != null && size in 1L..8_388_608L

    fun limit(duration: Long) = if (duration in 1..15_000L) duration else 6_000L
}

/** One active decoder and one temporary decrypted file, both released on handoff or view exit. */
internal class VideoNotePlayer(
    private val context: Context,
    private val loader: MatrixMediaLoader,
    private val scope: CoroutineScope,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val visited = mutableSetOf<NoteId>()
    private val resume = androidx.compose.runtime.mutableStateMapOf<NoteId, Long>()
    private var download: Job? = null
    private var file: MediaFile? = null
    private var focusBlocked = false
    private var recording = false
    private var resumed = false
    var active by mutableStateOf<NoteId?>(null)
        private set
    var player by mutableStateOf<ExoPlayer?>(null)
        private set
    var preview by mutableStateOf(false)
        private set
    var fullscreen by mutableStateOf(false)
        private set
    var playing by mutableStateOf(false)
        private set
    var position by mutableLongStateOf(0L)
        private set
    var duration by mutableLongStateOf(0L)
        private set
    var failed by mutableStateOf<NoteId?>(null)
        private set

    private val available get() = resumed && !focusBlocked && !recording && audio?.mode == AudioManager.MODE_NORMAL

    fun foreground(value: Boolean) {
        resumed = value
        if (!value) close()
    }

    fun block(value: Boolean) {
        focusBlocked = value
        if (value) close()
    }

    fun capture(value: Boolean) {
        recording = value
        if (value) close()
    }

    fun auto(id: NoteId, media: TranscriptMedia, bytes: Long?) {
        if (!available || active != null || id in visited || audio?.isMusicActive == true) return
        val network = context.getSystemService(ConnectivityManager::class.java)
        val unmetered = network != null && network.activeNetwork != null && !network.isActiveNetworkMetered
        if (PreviewPolicy.allowed(bytes, unmetered, android.animation.ValueAnimator.areAnimatorsEnabled(), visible = true)) {
            start(id, media, silent = true)
        }
    }

    fun toggle(id: NoteId, media: TranscriptMedia) {
        if (!available) return
        if (active != id) {
            start(id, media, silent = false)
        } else if (preview) {
            preview = false
            position = 0L
            player?.apply {
                seekTo(0L)
                setAudioAttributes(AudioAttributes.DEFAULT, true)
                volume = 1f
                play()
            }
        } else {
            player?.apply {
                if (playWhenReady && playbackState != Player.STATE_ENDED) {
                    pause()
                } else {
                    if (playbackState == Player.STATE_ENDED) seekTo(0L)
                    play()
                }
            }
        }
    }

    fun expand(id: NoteId, media: TranscriptMedia) {
        if (!available) return
        if (active != id || preview) toggle(id, media)
        fullscreen = active == id
    }

    fun minimize() {
        fullscreen = false
    }

    fun savedPosition(id: NoteId) = resume[id] ?: 0L

    fun seek(millis: Long) {
        if (preview || player == null) return
        position = millis.coerceIn(0L, duration)
        player?.seekTo(position)
    }

    private fun start(id: NoteId, media: TranscriptMedia, silent: Boolean) {
        close()
        active = id
        visited.add(id)
        failed = null
        preview = silent
        position = if (silent) 0L else resume[id] ?: 0L
        duration = 0L
        download = scope.launch(Dispatchers.Main) {
            try {
                val handle = loader.downloadMediaFile(media.mediaSource, media.mimeType, media.filename).getOrThrow()
                if (!kotlinx.coroutines.currentCoroutineContext().isActive || active != id || !available) {
                    handle.close()
                    if (active == id && !available) close()
                    return@launch
                }
                file = handle
                val instance = ExoPlayer.Builder(context).build()
                player = instance
                instance.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (player === instance) playing = isPlaying
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (player !== instance) return
                        if (playbackState == Player.STATE_READY) duration = instance.duration.coerceAtLeast(0L)
                        if (playbackState == Player.STATE_ENDED) {
                            if (preview) close() else position = duration
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (player === instance) fail(id)
                    }
                })
                instance.setAudioAttributes(AudioAttributes.DEFAULT, !preview)
                instance.setHandleAudioBecomingNoisy(true)
                instance.volume = if (preview) 0f else 1f
                instance.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(handle.path()))), position)
                instance.prepare()
                instance.play()
                while (player === instance) {
                    delay(200)
                    if (!available) {
                        close()
                    } else if (player === instance && instance.isPlaying) {
                        position = instance.currentPosition
                        if (preview && position >= PreviewPolicy.limit(duration)) close()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (active == id) fail(id)
            }
        }
    }

    private fun fail(id: NoteId) {
        failed = id
        close()
    }

    fun leave(id: NoteId) {
        if (active == id) close()
    }

    fun close() {
        val old = player
        val id = active
        if (id != null && old != null && !preview) {
            resume[id] = if (old.playbackState == Player.STATE_ENDED) 0L else old.currentPosition
        }
        active = null
        fullscreen = false
        playing = false
        player = null
        download?.cancel()
        download = null
        val previousFile = file
        file = null
        try {
            old?.release()
        } finally {
            previousFile?.close()
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.messagecomposer

import android.annotation.SuppressLint
import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.camera.view.video.AudioConfig
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

internal class FrontVideoCapture(private val context: Context) {
    var camera by mutableStateOf<LifecycleCameraController?>(null)
        private set
    private var recording: Recording? = null
    private var onStartFailure: (() -> Unit)? = null
    private var onBound: (() -> Unit)? = null
    private var discard = false
    private var completion = VideoCaptureCompletion()
    var ready by mutableStateOf(false)
        private set
    var duration by mutableStateOf(Duration.ZERO)
        private set
    var levels by mutableStateOf(emptyList<Float>())
        private set

    @SuppressLint("MissingPermission")
    fun start(onClip: (File, Long, Boolean) -> Unit, onFailure: () -> Unit) {
        if (camera != null) return
        val controller = LifecycleCameraController(context)
        val executor = ContextCompat.getMainExecutor(context)
        controller.cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
        controller.setEnabledUseCases(CameraController.VIDEO_CAPTURE)
        completion = VideoCaptureCompletion()
        ready = false
        duration = Duration.ZERO
        levels = emptyList()
        discard = false
        camera = controller
        onStartFailure = onFailure
        onBound = { controller.initializationFuture.addListener({
            if (camera !== controller) return@addListener
            var temp: File? = null
            try {
                controller.initializationFuture.get()
                check(controller.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA))
                val file = File.createTempFile("short-video-", ".mp4", context.cacheDir)
                temp = file
                recording = controller.startRecording(
                    FileOutputOptions.Builder(file).setDurationLimitMillis(60_000L).build(),
                    AudioConfig.create(true),
                    executor,
                ) { event ->
                    if (event is VideoRecordEvent.Status && camera === controller) {
                        val stats = event.recordingStats
                        duration = stats.recordedDurationNanos.nanoseconds
                        val amplitude = stats.audioStats.audioAmplitude.toFloat()
                        if (amplitude.isFinite() && amplitude >= 0f) levels = (levels + amplitude.coerceAtMost(1f)).takeLast(48)
                        if (stats.numBytesRecorded > 0) ready = true
                    }
                    if (event is VideoRecordEvent.Finalize) {
                        val current = camera === controller
                        val usable = !event.hasError() || event.error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED ||
                            (event.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE && event.recordingStats.recordedDurationNanos > 0)
                        val keep = current && !discard && usable && file.length() > 0
                        if (current) {
                            onStartFailure = null
                            recording = null
                            camera = null
                        }
                        controller.unbind()
                        if (keep) onClip(file, event.recordingStats.recordedDurationNanos / 1_000_000L, completion.send)
                        else {
                            file.delete()
                            if (current && !discard) onFailure()
                        }
                    }
                }
            } catch (_: Exception) {
                temp?.delete()
                onStartFailure = null
                camera = null
                controller.unbind()
                onFailure()
            }
        }, executor) }
    }

    fun detach(controller: LifecycleCameraController) {
        if (camera === controller && !completion.requested) stop(cancel = true)
    }

    fun bind(owner: androidx.lifecycle.LifecycleOwner) {
        camera?.bindToLifecycle(owner)
        onBound?.invoke()
        onBound = null
    }

    fun stop(cancel: Boolean = false, send: Boolean = false) {
        val controller = camera ?: return
        discard = discard || cancel
        if (!completion.request(send && !cancel)) return
        val clip = recording
        if (clip == null) {
            onBound = null
            camera = null
            controller.unbind()
            if (!cancel) onStartFailure?.invoke()
            onStartFailure = null
        } else clip.stop()
    }
}

// A send pressed while CameraX is finalizing upgrades the pending pause without stopping twice.
internal class VideoCaptureCompletion {
    var requested = false
        private set
    var send = false
        private set

    fun request(sendAfterSave: Boolean): Boolean {
        send = send || sendAfterSave
        if (requested) return false
        requested = true
        return true
    }
}

@Composable
internal fun FrontVideoPreview(state: FrontVideoCapture) {
    val camera = state.camera ?: return
    val owner = LocalLifecycleOwner.current
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { context ->
                PreviewView(context).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FIT_CENTER
                    controller = camera
                }
            },
            update = { it.controller = camera },
            modifier = Modifier.height(if (landscape) 124.dp else 208.dp)
                .aspectRatio(if (landscape) 16f / 9f else 9f / 16f)
                .clip(RoundedCornerShape(12.dp)).background(Color.Black),
        )
    }
    DisposableEffect(camera, owner) {
        state.bind(owner)
        onDispose { state.detach(camera) }
    }
}

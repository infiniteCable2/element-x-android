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
import androidx.compose.foundation.layout.fillMaxWidth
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

internal class FrontVideoCapture(private val context: Context) {
    var camera by mutableStateOf<LifecycleCameraController?>(null)
        private set
    private var recording: Recording? = null
    private var onBound: (() -> Unit)? = null
    private var discard = false
    private var finished = false
    private var quickSend = false

    @SuppressLint("MissingPermission")
    fun start(onClip: (File, Long, Boolean) -> Unit, onFailure: () -> Unit) {
        if (camera != null) return
        val controller = LifecycleCameraController(context)
        val executor = ContextCompat.getMainExecutor(context)
        controller.cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
        controller.setEnabledUseCases(CameraController.VIDEO_CAPTURE)
        finished = false
        quickSend = false
        discard = false
        camera = controller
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
                    if (event is VideoRecordEvent.Finalize) {
                        val current = camera === controller
                        val usable = !event.hasError() || event.error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
                        val keep = current && !discard && usable && file.length() > 0
                        if (current) {
                            recording = null
                            camera = null
                        }
                        controller.unbind()
                        if (keep) onClip(file, event.recordingStats.recordedDurationNanos / 1_000_000L, quickSend)
                        else {
                            file.delete()
                            if (current && !discard) onFailure()
                        }
                    }
                }
            } catch (_: Exception) {
                temp?.delete()
                camera = null
                controller.unbind()
                onFailure()
            }
        }, executor) }
    }

    fun bind(owner: androidx.lifecycle.LifecycleOwner) {
        camera?.bindToLifecycle(owner)
        onBound?.invoke()
        onBound = null
    }

    fun stop(cancel: Boolean = false, send: Boolean = false) {
        val controller = camera ?: return
        discard = discard || cancel
        if (finished) return
        finished = true
        quickSend = send && !cancel
        val clip = recording
        if (clip == null) {
            onBound = null
            camera = null
            controller.unbind()
        } else clip.stop()
    }
}

@Composable
internal fun FrontVideoPreview(state: FrontVideoCapture) {
    val camera = state.camera ?: return
    val owner = LocalLifecycleOwner.current
    AndroidView(
        factory = { context -> PreviewView(context).also { it.controller = camera } },
        update = { it.controller = camera },
        modifier = Modifier.fillMaxWidth().height(144.dp),
    )
    DisposableEffect(camera, owner) {
        state.bind(owner)
        onDispose { state.stop(cancel = true) }
    }
}

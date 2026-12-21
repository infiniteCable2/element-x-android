/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.features.call.api.CallAudioHandoff
import io.element.android.libraries.architecture.bindings
import io.element.android.x.BuildConfig
import io.element.android.x.di.AppBindings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** The active Android assistant owns this local capture. The model never receives audio from an active call. */
internal object AssistantWakeWord {
    enum class Status { Off, Starting, Listening, Detected, Paused, Unavailable, Failed }

    private val mutableStatus = MutableStateFlow(Status.Off)
    val status = mutableStatus.asStateFlow()
    private val serviceLifetime = Mutex()
    private val handoff = CallMicrophoneHandoff()

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    suspend fun run(context: Context, isActive: () -> Boolean) = serviceLifetime.withLock {
        if (!BuildConfig.HAS_ASSISTANT_WAKE_WORD || !isActive()) return@withLock
        val bindings = context.bindings<AppBindings>()
        val preferences = bindings.preferencesStore()
        val controller = bindings.assistantVoiceController()
        try {
            preferences.getAssistantWakeWordEnabledFlow().collectLatest { enabled ->
                if (!enabled) {
                    mutableStatus.value = Status.Off
                    return@collectLatest
                }
                while (isActive()) {
                    if (handoff.inCall) {
                        mutableStatus.value = Status.Paused
                        delay(250)
                        continue
                    }
                    val target = controller.wakeWordTarget()
                    if (target == null) {
                        mutableStatus.value = if (controller.hasCallInProgress()) Status.Paused else Status.Unavailable
                        delay(1_000)
                        continue
                    }
                    mutableStatus.value = Status.Starting
                    val detected = supervisorScope {
                        val capture = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                            listen(context) { isActive() && controller.wakeWordTarget() == target }
                        }
                        if (!handoff.register(capture)) {
                            capture.cancel()
                            return@supervisorScope false
                        }
                        try {
                            capture.await()
                        } catch (_: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            false
                        } catch (_: Exception) {
                            mutableStatus.value = Status.Failed
                            false
                        } catch (_: LinkageError) {
                            mutableStatus.value = Status.Failed
                            false
                        } finally {
                            handoff.unregister(capture)
                        }
                    }
                    if (detected && isActive() && controller.wakeWordTarget() == target && AssistantVoiceService.activateFromWakeWord(target)) {
                        mutableStatus.value = Status.Detected
                        withTimeoutOrNull(4_000) { controller.activeAttempt.first { it != null } }
                    }
                    delay(if (mutableStatus.value == Status.Failed) 5_000 else 250)
                }
            }
        } finally {
            mutableStatus.value = Status.Off
        }
    }

    suspend fun takeMicrophone(): AutoCloseable? = handoff.acquire()

    private suspend fun listen(context: Context, canContinue: suspend () -> Boolean): Boolean {
        val input = File.createTempFile("assistant-wakeword", ".tflite", context.cacheDir)
        try {
            context.assets.open("wakeword.tflite").use { source -> input.outputStream().use { source.copyTo(it) } }
            val handle = AssistantWakeWordNative.open(input.absolutePath)
            check(handle != 0L)
            try {
                return capture(context, handle, canContinue)
            } finally {
                AssistantWakeWordNative.close(handle)
            }
        } finally {
            input.delete()
        }
    }

    private suspend fun capture(context: Context, handle: Long, canContinue: suspend () -> Boolean): Boolean {
        val rate = 16_000
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(rate, channel, encoding)
        check(minimum > 0)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            mutableStatus.value = Status.Unavailable
            return false
        }
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, channel, encoding, maxOf(minimum, 2_560))
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val samples = ShortArray(320)
            var nextCheck = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val now = SystemClock.elapsedRealtime()
                if (now >= nextCheck) {
                    if (!withContext(Dispatchers.Main.immediate) { canContinue() }) return false
                    val silenced = Build.VERSION.SDK_INT >= 29 && recorder.activeRecordingConfiguration?.isClientSilenced == true
                    mutableStatus.value = if (silenced) Status.Paused else Status.Listening
                    nextCheck = now + 500
                }
                val size = recorder.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
                check(size >= 0)
                if (size == 0) {
                    delay(20)
                    continue
                }
                val score = AssistantWakeWordNative.feed(handle, samples, size)
                check(score != -1.0)
                if (score >= BuildConfig.ASSISTANT_WAKE_WORD_CUTOFF) return true
            }
        } finally {
            recorder.release()
        }
    }
}

@ContributesBinding(AppScope::class)
class DefaultCallAudioHandoff : CallAudioHandoff {
    override suspend fun acquire(): AutoCloseable? = AssistantWakeWord.takeMicrophone()
}

/** One owner across accounts and engines. Register a lazy reader before it can touch AudioRecord. */
internal class CallMicrophoneHandoff {
    private var owner: Any? = null
    private var reader: Deferred<Boolean>? = null
    val inCall: Boolean get() = synchronized(this) { owner != null }

    @Synchronized
    fun register(job: Deferred<Boolean>): Boolean {
        if (owner != null || reader != null) return false
        reader = job
        return true
    }

    @Synchronized
    fun unregister(job: Deferred<Boolean>) {
        if (reader === job) reader = null
    }

    suspend fun acquire(): AutoCloseable? {
        val token = Any()
        val previous = synchronized(this) {
            if (owner != null) return null
            owner = token
            reader
        }
        val lease = AutoCloseable { synchronized(this) { if (owner === token) owner = null } }
        try {
            previous?.cancelAndJoin()
            return lease
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
    }
}

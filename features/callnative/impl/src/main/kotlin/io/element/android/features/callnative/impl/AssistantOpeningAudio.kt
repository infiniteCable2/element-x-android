/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.callnative.impl

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

data class AssistantOpeningAudioOffer(val peer: AssistantVoicePeer, val sessionId: String)

data class AssistantOpeningAudioState(
    val offer: AssistantOpeningAudioOffer,
    val verified: Boolean = false,
    val acknowledgedSample: Long = 0,
    val handoff: AssistantOpeningAudioHandoff? = null,
)

sealed interface AssistantOpeningAudioHandoff {
    data class Live(val startSample: Long) : AssistantOpeningAudioHandoff
    data object Discarded : AssistantOpeningAudioHandoff
}

sealed interface AssistantOpeningAudioCommand {
    data object Probe : AssistantOpeningAudioCommand
    class Append(val startSample: Long, val endSample: Long, val pcm: ByteArray) : AssistantOpeningAudioCommand
    data class Live(val startSample: Long) : AssistantOpeningAudioCommand
    data object Discard : AssistantOpeningAudioCommand
}

interface AssistantVoiceOpeningAudio {
    val state: StateFlow<AssistantOpeningAudioState?>
    suspend fun send(offer: AssistantOpeningAudioOffer, command: AssistantOpeningAudioCommand): Boolean
}

internal object AssistantOpeningAudioEvent {
    private const val FRAME_SAMPLES = 480L
    private const val MAX_SAMPLES = 800L * FRAME_SAMPLES
    private const val MAX_BATCH_SAMPLES = 8L * FRAME_SAMPLES

    fun request(
        roomId: String,
        requestId: String,
        state: AssistantOpeningAudioState,
        command: AssistantOpeningAudioCommand,
    ): String? {
        if (command !is AssistantOpeningAudioCommand.Probe && (!state.verified || state.handoff != null)) return null
        return buildJsonObject {
            put("version", 1)
            put("room_id", roomId)
            put("request_id", requestId)
            put("talk_session_id", state.offer.sessionId)
            put("direction", "input")
            put("medium", "audio")
            when (command) {
                AssistantOpeningAudioCommand.Probe -> put("type", "opening_probe")
                is AssistantOpeningAudioCommand.Append -> {
                    val count = command.endSample - command.startSample
                    if (!validPosition(command.startSample) || !validPosition(command.endSample) ||
                        count !in 1..MAX_BATCH_SAMPLES || command.pcm.size.toLong() != count * 2
                    ) return null
                    put("type", "opening_append")
                    put("start_sample", command.startSample)
                    put("end_sample", command.endSample)
                    put("pcm", Base64.Default.encode(command.pcm))
                }
                is AssistantOpeningAudioCommand.Live -> {
                    if (command.startSample != state.acknowledgedSample) return null
                    put("type", "opening_live")
                    put("live_start_sample", command.startSample)
                }
                AssistantOpeningAudioCommand.Discard -> put("type", "opening_discard")
            }
        }.toString()
    }

    fun receive(state: AssistantOpeningAudioState, deviceId: String, payload: JsonObject): AssistantOpeningAudioState {
        if (state.handoff != null || deviceId != state.offer.peer.deviceId ||
            payload["talk_session_id"] != JsonPrimitive(state.offer.sessionId) ||
            payload["direction"] != JsonPrimitive("input") || payload["medium"] != JsonPrimitive("audio")
        ) return state
        val type = payload["type"]
        if (type == JsonPrimitive("opening_ready")) return state.copy(verified = true)
        if (!state.verified) return state
        return when (type) {
            JsonPrimitive("opening_ack") -> {
                val end = payload.position("end_sample")?.takeIf { it > state.acknowledgedSample } ?: return state
                state.copy(acknowledgedSample = end)
            }
            JsonPrimitive("opening_live_applied") -> {
                val start = payload.position("live_start_sample")?.takeIf { it == state.acknowledgedSample } ?: return state
                state.copy(handoff = AssistantOpeningAudioHandoff.Live(start))
            }
            JsonPrimitive("opening_discard_applied") -> state.copy(handoff = AssistantOpeningAudioHandoff.Discarded)
            else -> state
        }
    }

    private fun JsonObject.position(key: String): Long? =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()?.takeIf(::validPosition)

    private fun validPosition(value: Long): Boolean = value in 0..MAX_SAMPLES && value % FRAME_SAMPLES == 0L
}

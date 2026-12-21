/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.callnative.impl

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/** Called under AssistantRtcStateEvents' lock, after the authenticated envelope has been checked. */
internal class AssistantTalkEvents {
    private val mutableStates = MutableStateFlow<Map<AssistantVoicePeer, TalkSessionState>>(emptyMap())
    val states = mutableStates.asStateFlow()
    private var offers = emptyMap<AssistantVoicePeer, String>()
    private val retired = linkedSetOf<Pair<String, String>>()
    private val pending = ArrayDeque<Pair<String, TalkEvent>>()
    private val history = linkedMapOf<Pair<String, String>, TalkSessionState>()
    private val seen = linkedSetOf<Triple<String, String, String>>()

    fun updateOffers(newOffers: Map<AssistantVoicePeer, String>) {
        offers.forEach { (peer, session) ->
            if (newOffers[peer] != session) retired.add(peer.deviceId to session)
        }
        while (retired.size > 256) retired.remove(retired.first())
        offers = newOffers.entries.take(32).associate { it.toPair() }
        val offeredDeviceCount = offers.size
        if (offeredDeviceCount != mutableStates.value.size) {
            Timber.tag("AssistantTalk").d("Talk offers: %d active", offeredDeviceCount)
        }
        mutableStates.value = offers.mapValues { (peer, session) ->
            mutableStates.value[peer]?.takeIf { it.sessionId == session } ?: history[peer.deviceId to session] ?: TalkSessionState(session, -1)
        }
        val waiting = pending.toList()
        pending.clear()
        waiting.sortedBy { it.second.sequence }.forEach { (device, event) -> receive(device, event) }
    }

    fun receive(device: String, event: TalkEvent) {
        if (event.isActivity && event.activity == null || !event.isActivity && event.inputOutcome == null) return
        val peer = offers.keys.firstOrNull { it.deviceId == device && offers[it] == event.sessionId }
        if (peer == null) {
            // The first update of a successor can overtake its membership sync.
            if ((device to event.sessionId) in retired) return
            // Audio readiness can arrive before the Talk offer. Buffer until the same device and
            // Talk session are explicitly offered, including when the device is already audio-ready.
            if (event.isActivity) {
                if (pending.any { (sender, previous) ->
                    sender == device && previous.sessionId == event.sessionId && previous.isActivity && previous.sequence >= event.sequence
                }) {
                    return
                }
                pending.removeAll { (sender, previous) -> sender == device && previous.sessionId == event.sessionId && previous.isActivity }
            }
            if (pending.size == 64) pending.removeFirst()
            pending.addLast(device to event)
            return
        }
        val identity = Triple(device, event.sessionId, event.id)
        if (!seen.add(identity)) return
        if (seen.size > 256) seen.remove(seen.first())
        val previous = mutableStates.value[peer]
        val state = previous.accept(event) ?: return
        val activity = state.activity
        if (activity != null && previous?.activity != activity) {
            Timber.tag("AssistantTalk").d(
                "Talk status: connection=%s input=%s work=%d/%d/%d output=%s/%s",
                activity.connection,
                activity.input.phase,
                activity.work.pending,
                activity.work.queued,
                activity.work.running,
                activity.output.state,
                activity.output.purpose,
            )
        }
        mutableStates.value = mutableStates.value + (peer to state)
        // Only watermarks survive withdrawal. Reoffering a session cannot resurrect its old UI.
        history[device to event.sessionId] = state.copy(activity = null, inputOutcome = null)
        if (history.size > 64) history.remove(history.keys.first())
    }

    fun clear() {
        offers = emptyMap()
        retired.clear()
        history.clear()
        seen.clear()
        pending.clear()
        mutableStates.value = emptyMap()
    }
}

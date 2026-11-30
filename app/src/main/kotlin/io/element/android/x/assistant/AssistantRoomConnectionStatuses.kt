/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.callnative.impl.TalkActivity
import io.element.android.features.home.api.RoomConnectionStatus
import io.element.android.features.home.api.RoomConnectionStatus.Connection
import io.element.android.features.home.api.RoomConnectionStatuses
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
internal class AssistantRoomConnectionStatuses(
    private val prefs: AppPreferencesStore,
    private val nodes: AssistantNodeCoordinator,
    private val voice: AssistantVoiceController,
) : RoomConnectionStatuses {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observe(sessionId: SessionId) = combine(
        prefs.getAssistantChatFlow()
            .map { it?.takeIf { chat -> chat.sessionId == sessionId && chat.networkNodeEnabled }?.roomId }
            .distinctUntilChanged()
            .flatMapLatest { roomId ->
                if (roomId == null) flowOf(null)
                else nodes.observeStatus(sessionId, roomId).map { roomId to it.connection }
            },
        combine(prefs.getAndroidAssistantChatFlow(), voice.activeAttempt, voice.presentation) { chat, attempt, frame ->
            chat?.takeIf { it.sessionId == sessionId && it.voiceEnabled }
                ?.let { it.roomId to assistantConnection(it, attempt, frame) }
        }.distinctUntilChanged(),
    ) { node, assistant ->
        buildMap<RoomId, RoomConnectionStatus> {
            node?.let { (id, value) ->
                put(id, RoomConnectionStatus(node = when (value) {
                    AssistantToolboxStatus.Connection.Connected -> Connection.Connected
                    AssistantToolboxStatus.Connection.Connecting -> Connection.Connecting
                    AssistantToolboxStatus.Connection.Idle -> Connection.Disconnected
                }))
            }
            assistant?.let { (id, value) ->
                put(id, (get(id) ?: RoomConnectionStatus()).copy(assistant = value))
            }
        }
    }.distinctUntilChanged()
}

internal fun assistantConnection(chat: AssistantChat, attempt: String?, frame: AssistantVoiceOverlayState.Presentation): Connection = when {
    chat.confirmedAssistantUserId == null || chat.confirmedAssistantDeviceId == null -> Connection.Disconnected
    frame.attemptId == null || (attempt != null && frame.attemptId != attempt) ||
        frame.sessionId != chat.sessionId || frame.roomId != chat.roomId -> Connection.Confirmed
    frame.confirmedAssistantUserId != chat.confirmedAssistantUserId ||
        frame.confirmedAssistantDeviceId != chat.confirmedAssistantDeviceId -> Connection.Confirmed
    frame.voice.phase == AssistantVoicePhase.Failed -> Connection.Disconnected
    attempt == null || !frame.voice.phase.isOngoing -> Connection.Confirmed
    frame.voice.phase != AssistantVoicePhase.Connecting && !frame.voice.openingAudioPending &&
        frame.voice.activity?.connection == TalkActivity.Connection.READY -> Connection.Connected
    else -> Connection.Connecting
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantNavigation
import io.element.android.libraries.preferences.api.store.AssistantNavigationState
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.PreferenceDataStoreFactory
import io.element.android.libraries.sessionstorage.api.observer.SessionListener
import io.element.android.libraries.sessionstorage.api.observer.SessionObserver
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal data class ConfirmedAgent(val chat: AssistantChat, val agentId: String?) {
    fun sameGateway(other: ConfirmedAgent) = chat.sessionId == other.chat.sessionId &&
        chat.confirmedAssistantUserId == other.chat.confirmedAssistantUserId &&
        chat.confirmedAssistantDeviceId == other.chat.confirmedAssistantDeviceId
}

/** A local chat directory, independent of voice selection and device authorization. */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
class AssistantDirectory(
    factory: PreferenceDataStoreFactory,
    sessions: SessionObserver,
    private val preferences: AppPreferencesStore,
) : AssistantNavigation {
    private val selectionLock = Mutex()
    private val store = factory.create("assistant_chat_directory")

    init {
        sessions.addListener(object : SessionListener {
            override suspend fun onSessionDeleted(userId: String, wasLastSession: Boolean) {
                selectionLock.withLock {
                    val account = SessionId(userId)
                    if (preferences.getAndroidAssistantChatFlow().first()?.sessionId == account) preferences.setAndroidAssistantChat(null)
                    preferences.getAssistantChatFlow().first()?.takeIf { it.sessionId == account }?.let {
                        preferences.setAssistantChatEnabled(it, false)
                    }
                    store.edit {
                        it.remove(key(account))
                        it.remove(operatorKey(account))
                        it.remove(mainKey(account))
                        it.remove(visibleKey(account))
                    }
                }
            }
        })
    }

    private fun key(account: SessionId) = stringSetPreferencesKey(account.value)

    private fun operatorKey(account: SessionId) = stringPreferencesKey("operator:" + account.value)

    private fun mainKey(account: SessionId) = stringPreferencesKey("primary:" + account.value)
    private fun visibleKey(account: SessionId) = booleanPreferencesKey("visible:" + account.value)

    override fun navigation(account: SessionId) = combine(store.data, preferences.getAndroidAssistantChatFlow()) { data, voice ->
        val legacy = voice?.takeIf { it.sessionId == account && it.confirmedAssistantUserId != null && it.confirmedAssistantDeviceId != null }
        val agents = data[key(account)].orEmpty().mapNotNull { decode(account, it)?.chat }
        val previousOperator = data[operatorKey(account)]?.let { decode(account, it)?.chat }
        val main = data[mainKey(account)]?.let { decode(account, it)?.chat } ?: legacy
            ?: previousOperator?.takeIf { previous -> agents.any { it.hasSameConfirmedAssistantAs(previous) } } ?: agents.singleOrNull()
        val known = agents + listOfNotNull(main)
        AssistantNavigationState(data[visibleKey(account)] ?: known.isNotEmpty(), main, known.associateBy { it.roomId })
    }.distinctUntilChanged()

    override suspend fun setVisible(account: SessionId, visible: Boolean) {
        store.edit { it[visibleKey(account)] = visible }
    }

    internal suspend fun selectMain(agent: ConfirmedAgent) = selectionLock.withLock {
        val chat = agent.chat
        val encoded = encode(agent)
        val previousVoice = preferences.getAndroidAssistantChatFlow().first()
        val previous = navigation(chat.sessionId).first().main
        val node = preferences.getAssistantChatFlow().first()
        if (node?.sessionId == chat.sessionId && (!node.hasSameTargetAs(chat) || previous?.hasSameConfirmedAssistantAs(chat) == false)) {
            preferences.setAssistantChatEnabled(node, false)
        }
        store.edit {
            previousVoice?.takeIf { old -> old.sessionId != chat.sessionId && old.confirmedAssistantUserId != null &&
                old.confirmedAssistantDeviceId != null && mainKey(old.sessionId) !in it }?.let { old ->
                it[mainKey(old.sessionId)] = encode(ConfirmedAgent(old, null))
            }
            it[mainKey(chat.sessionId)] = encoded
            it[operatorKey(chat.sessionId)] = encoded
        }
        preferences.setAndroidAssistantChat(chat)
    }

    internal fun operator(account: SessionId) = store.data.map { prefs -> prefs[operatorKey(account)]?.let { decode(account, it)?.chat } }

    internal fun agents(account: SessionId) = store.data.map { prefs -> prefs[key(account)].orEmpty().mapNotNull { decode(account, it) } }

    internal suspend fun register(agent: ConfirmedAgent, replace: Set<ConfirmedAgent> = emptySet()): Boolean {
        val chat = agent.chat
        if (chat.confirmedAssistantUserId == null || chat.confirmedAssistantDeviceId == null) return false
        val key = key(chat.sessionId)
        var accepted = false
        store.edit { prefs ->
            val rows = prefs[key].orEmpty()
            val existing = rows.mapNotNull { decode(chat.sessionId, it) }
            val collisions = existing.filter { conflicts(it, agent) }.toSet()
            if (collisions != replace) return@edit
            // Freeze an unambiguous pre-upgrade selection before adding a second conversation.
            if (mainKey(chat.sessionId) !in prefs && existing.size == 1 && existing.single() !in collisions) {
                val legacyVoice = preferences.getAndroidAssistantChatFlow().first()
                if (legacyVoice?.sessionId != chat.sessionId || legacyVoice.hasSameConfirmedAssistantAs(existing.single().chat)) {
                    prefs[mainKey(chat.sessionId)] = rows.single { decode(chat.sessionId, it) == existing.single() }
                }
            }
            val retainedId = agent.agentId ?: existing.firstOrNull { it.chat.hasSameConfirmedAssistantAs(chat) }?.agentId
            val encoded = encode(agent.copy(agentId = retainedId))
            prefs[key] = rows.filterTo(mutableSetOf()) { row ->
                val saved = decode(chat.sessionId, row)
                saved?.chat?.roomId != chat.roomId && saved !in collisions
            } + encoded
            accepted = true
        }
        return accepted
    }

    private fun encode(agent: ConfirmedAgent) = with(agent.chat) {
        JsonArray(listOf(roomId.value, requireNotNull(confirmedAssistantUserId), requireNotNull(confirmedAssistantDeviceId),
            agent.agentId.orEmpty()).map(::JsonPrimitive)).toString()
    }

    private fun decode(account: SessionId, encoded: String): ConfirmedAgent? = runCatching {
        val parts = Json.parseToJsonElement(encoded) as JsonArray
        require(parts.size == 4)
        val (room, peer, device, id) = parts.map { it.jsonPrimitive.content }
        ConfirmedAgent(AssistantChat(account, RoomId(room), confirmedAssistantUserId = peer, confirmedAssistantDeviceId = device), id.ifEmpty { null })
    }.getOrNull()

    internal companion object {
        fun conflicts(saved: ConfirmedAgent, candidate: ConfirmedAgent): Boolean {
            if (saved.chat.sessionId != candidate.chat.sessionId) return false
            if (saved.chat.roomId == candidate.chat.roomId) {
                return !saved.sameGateway(candidate) ||
                (saved.agentId != null && candidate.agentId != null && saved.agentId != candidate.agentId)
            }
            return saved.sameGateway(candidate) && (saved.agentId == null || candidate.agentId == null || saved.agentId == candidate.agentId)
        }
    }
}

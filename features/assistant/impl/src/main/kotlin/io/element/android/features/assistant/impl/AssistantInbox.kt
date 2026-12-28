/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.assistant.api.AgentQuestion
import io.element.android.features.assistant.api.AgentQuestions
import io.element.android.features.assistant.api.ApprovalRef
import io.element.android.features.assistant.api.ApprovalReview
import io.element.android.features.assistant.api.ApprovalReviewer
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.DeviceAdministration
import io.element.android.features.assistant.api.GatewayDevice
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AttentionItems(
    val approvals: List<ApprovalReview.Pending>,
    val questions: List<AgentQuestion>,
    val pairings: List<GatewayDevice>,
) {
    val count get() = approvals.size + questions.size + pairings.size
}

data class AssistantInboxState(
    val target: OperatorTarget? = null,
    val items: AttentionItems? = null,
    val availableMethods: Set<String> = emptySet(),
    val paired: Boolean = false,
    val unavailable: Boolean = false,
    val signInDenied: Boolean = false,
    val closed: Map<ApprovalRef, ApprovalReview.Closed> = emptyMap(),
)

@SingleIn(AppScope::class)
@Inject
class AssistantInbox(private val access: AssistantOperatorAccess) {
    data class ResultHint(val target: OperatorTarget, val ref: ApprovalRef, val eventId: String)
    private val mutableResultHints = MutableStateFlow<List<ResultHint>>(emptyList())
    val resultHints = mutableResultHints.asStateFlow()
    fun observeResult(hint: ResultHint) {
        mutableResultHints.update { (it.filterNot { previous -> previous == hint }.takeLast(63) + hint) }
    }

    private val refreshLock = Mutex()
    private val mutable = MutableStateFlow(AssistantInboxState())
    val state = mutable.asStateFlow()
    private val hints = MutableSharedFlow<OperatorTarget>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changes = hints.asSharedFlow()
    fun discardExpired(target: OperatorTarget, now: Long) {
        mutable.update { state ->
            val items = state.items ?: return@update state
            if (state.target != target) return@update state
            state.copy(items = items.copy(approvals = items.approvals.filter { it.expiresAtMillis > now }, questions = items.questions.filter {
                it.expiresAtMillis >
                now
            }))
        }
    }

    fun onHint(account: SessionId, room: RoomId, peer: UserId) {
        mutable.value.target?.takeIf { it.account == account && it.room == room && it.peer == peer }?.let(hints::tryEmit)
    }

    suspend fun refresh(account: SessionId) = refreshLock.withLock {
        val target = try {
            access.currentTarget(account)?.takeIf { it.account == account }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutable.value = AssistantInboxState(unavailable = true)
            return@withLock
        }
        if (target != mutable.value.target || target == null) mutable.value = AssistantInboxState(target)
        if (target == null) return@withLock
        try {
            if (!access.isPaired(target)) {
                mutable.value = AssistantInboxState(target)
                return@withLock
            }
            val result = access.withSession(target) { session ->
                val reviewer = ApprovalReviewer(session)
                val approvals = if ("approval.get" in session.methods) {
                    reviewer.list().mapNotNull { ref ->
                    (reviewer.get(ref) as? ApprovalReview.Pending)?.takeIf { it.expiresAtMillis > System.currentTimeMillis() }
                }
                } else {
                    emptyList()
                }
                val questions = if ("question.list" in
                    session.methods) {
                        AgentQuestions(session).list().filter { it.expiresAtMillis > System.currentTimeMillis() }
                    } else {
                        emptyList()
                    }
                val pairings = if (session.methods.any { it == "node.pair.list" || it == "device.pair.list" }) {
                    DeviceAdministration(
                        session
                    ).list().pending
                } else {
                    emptyList()
                }
                val unique = AttentionItems(
                    approvals.distinctBy { it.ref }.sortedBy { it.expiresAtMillis },
                    questions.distinctBy { it.id },
                    pairings.distinctBy { Triple(it.owner, it.id, it.requestId) },
                )
                AssistantInboxState(target, unique, session.methods, paired = true)
            }
            mutable.value = if (access.currentTarget(account) == target) result.copy(closed = mutable.value.closed) else AssistantInboxState()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            mutable.value = AssistantInboxState(target = target, unavailable = true, signInDenied = failure is OperatorSignInDenied)
        }
    }

    /** Keep only canonical terminal states, scoped to the currently selected peer. */
    fun recordClosed(target: OperatorTarget, result: ApprovalReview.Closed) {
        mutable.update { current ->
            if (current.target != target) return@update current
            val items = current.items
            current.copy(
                items = items?.copy(approvals = items.approvals.filterNot { it.ref == result.ref }),
                closed = (current.closed.entries.filter { it.key != result.ref }.takeLast(63).associate { it.toPair() } + (result.ref to result)),
            )
        }
    }
}

@ContributesTo(AppScope::class)
interface AssistantConsoleBindings {
    fun workDirectory(): io.element.android.libraries.preferences.api.store.AssistantNavigation
    fun workSource(): io.element.android.libraries.preferences.api.store.AssistantProgressSource
    fun conversationOpener(): AssistantConversationOpener
    fun assistantOperator(): AssistantOperatorAccess
    fun managementAccess(): ManagementAccess
    fun matrixAccounts(): MatrixAccounts
    fun verifiedLinks(): VerifiedOperatorLinks
    fun assistantInbox(): AssistantInbox
    fun lockScreenService(): LockScreenService
}

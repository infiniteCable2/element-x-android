/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AgentQuestion
import io.element.android.features.assistant.api.AgentQuestions
import io.element.android.features.assistant.api.ApprovalKind
import io.element.android.features.assistant.api.ApprovalRef
import io.element.android.features.assistant.api.ApprovalReview
import io.element.android.features.assistant.api.ApprovalReviewer
import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.DeviceAdministration
import io.element.android.features.assistant.api.GatewayDevice
import io.element.android.features.assistant.api.GatewayDevices
import io.element.android.features.assistant.api.GatewayReport
import io.element.android.features.assistant.api.OperatorBootstrapInvalid
import io.element.android.features.assistant.api.OperatorConfirmationRequired
import io.element.android.features.assistant.api.OperatorPublicIdentity
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.assistant.api.PairingUpgradeRejected
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.timeline.item.event.ApprovalDecision
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val GATEWAY_SNAPSHOT_MS = 60_000L

internal sealed interface ConsolePage {
    data class Inventory(val sites: Boolean) : ConsolePage
    data class PairRequest(val request: String, val owner: String, val id: String) : ConsolePage
    data object Inbox : ConsolePage
    data object Devices : ConsolePage
    data class Report(val report: GatewayReport) : ConsolePage
    data class History(val cursor: String? = null) : ConsolePage
    data class Approval(val ref: ApprovalRef) : ConsolePage
    data class Question(val id: String) : ConsolePage
    data class Device(val device: GatewayDevice) : ConsolePage
}

internal enum class PairingStep { EnterCode, Waiting, Unconfirmed, NewCode }

internal enum class InventoryNotice { Unconfirmed, ChangeDenied, SiteRemovalDenied }

internal class SetupOffer(val target: OperatorTarget, val operator: String, val pairingScope: String? = null)

internal sealed interface ConsoleContent {
    data class Stock(
        val owner: SetupOffer,
        val methods: Set<String>,
        val inventory: PersonalInventory,
        val notice: InventoryNotice? = null,
        val link: InventoryLink? = null,
        val canUpgrade: Boolean = false,
        val canResumeReview: Boolean = false,
    ) : ConsoleContent {
        val match: InventoryMatch? get() = link as? InventoryMatch
    }
    // Foreground readback only. No setup code, previous stock, write or pairing result is reusable.
    class InventoryInterrupted(val owner: SetupOffer, val notice: InventoryNotice?, val pending: InventoryLink.Pending?) : ConsoleContent
    data object InventoryUnavailable : ConsoleContent
    data object Loading : ConsoleContent
    data class Report(val data: GatewayReport.Snapshot) : ConsoleContent
    data object ReportExpired : ConsoleContent
    data object SignInDenied : ConsoleContent
    data object MissingTarget : ConsoleContent
    data object Unavailable : ConsoleContent
    data object WaitingForOwner : ConsoleContent
    data object UpgradeRejected : ConsoleContent
    data object UpgradeUnconfirmed : ConsoleContent
    data class Pair(val identity: OperatorPublicIdentity, val step: PairingStep = PairingStep.EnterCode, val recovery: Boolean = false) : ConsoleContent
    data class Inbox(val items: AttentionItems) : ConsoleContent
    data class Approval(val review: ApprovalReview, val canDecide: Boolean) : ConsoleContent
    data class Question(val question: AgentQuestion, val canAnswer: Boolean) : ConsoleContent
    data class Devices(
        val devices: GatewayDevices,
        val methods: Set<String>,
        val owner: SetupOffer?,
        val canUpgrade: Boolean,
        val recent: NodeReference? = null,
    ) : ConsoleContent {
        val offer = owner?.takeIf { NODE_SETUP in methods }
    }
    class Device(
        val device: GatewayDevice,
        val previous: GatewayDevice?,
        val methods: Set<String>,
        val operatorId: String?,
        val reference: NodeReference? = null,
    ) : ConsoleContent
    data class History(val entries: List<kotlin.Pair<String, ApprovalRef>>, val nextCursor: String?) : ConsoleContent
}

/** Owned by the foreground activity. Each action refers to the same personal target as the displayed data. */
internal class AssistantConsoleModel(
    private val access: AssistantOperatorAccess,
    private val inbox: AssistantInbox,
    val account: SessionId,
    private val initialTarget: OperatorTarget?,
    start: ConsolePage,
    private val scope: CoroutineScope,
) {
    private val mutablePage = MutableStateFlow(start)
    val page = mutablePage.asStateFlow()
    private val mutableContent = MutableStateFlow<ConsoleContent>(ConsoleContent.Loading)
    val content = mutableContent.asStateFlow()
    private val navigation = ArrayDeque<ConsolePage>()
    private var target = initialTarget
    // Public fingerprint only, bound to this foreground console. Never retain the setup code.
    private class SetupAttempt(val reference: NodeReference) {
        var pending: InventoryLink.Pending? = InventoryLink.Pending(reference, InventoryLink.Pending.State.AwaitingPairing)
    }

    private var lastAttempt: SetupAttempt? = null
    private var job: Job? = null

    private var bootstrap: CharArray? = null
    private var expiry: Job? = null

    private fun discardBootstrap() {
        bootstrap?.fill('\u0000')
        bootstrap = null
        expiry?.cancel()
        expiry = null
    }

    fun show(page: ConsolePage = mutablePage.value) {
        val interrupted = content.value as? ConsoleContent.InventoryInterrupted
        if (interrupted != null && page is ConsolePage.Inventory && page == mutablePage.value && target == interrupted.owner.target) {
            run { inventory(interrupted.owner.target, interrupted.owner.operator, interrupted.notice, interrupted.pending) }
            return
        }
        val pairing = content.value as? ConsoleContent.Pair
        if (page == mutablePage.value && pairing != null && bootstrap != null) {
            run {
                val current = access.currentTarget(account)
                if (current != null && current == target && access.publicIdentity(current) == pairing.identity) {
                    pairing
                } else {
                    discardBootstrap()
                    ConsoleContent.MissingTarget
                }
            }
            return
        }
        discardBootstrap()
        if (page != mutablePage.value) navigation.addLast(mutablePage.value)
        render(page)
    }

    fun back(): Boolean {
        discardBootstrap()
        val previous = navigation.removeLastOrNull() ?: return false
        render(previous)
        return true
    }

    private fun render(page: ConsolePage) {
        job?.cancel()
        mutablePage.value = page
        run {
            val current = access.currentTarget(account)?.takeIf { it.account == account && (target == null || it == target) }
            if (current == null) return@run ConsoleContent.MissingTarget
            target = current
            if (!access.isPaired(current)) return@run ConsoleContent.Pair(access.publicIdentity(current))
            // Only a fresh read can give a definitive sign-in error. A write may already have succeeded.
            try {
                load(current, page)
            } catch (_: OperatorSignInDenied) {
                ConsoleContent.SignInDenied
            }
        }
    }

    private suspend fun load(current: OperatorTarget, page: ConsolePage): ConsoleContent {
        if (page is ConsolePage.Inventory) return inventory(current)
        if (page == ConsolePage.Devices) return devices(current)
        if (page == ConsolePage.Inbox) {
            inbox.refresh(account)
            val snapshot = inbox.state.value
            check(snapshot.target == current)
            if (snapshot.signInDenied) return ConsoleContent.SignInDenied
            check(!snapshot.unavailable)
            return ConsoleContent.Inbox(requireNotNull(snapshot.items))
        }
        return access.withSession(current) { session ->
            when (page) {
                ConsolePage.Inbox, ConsolePage.Devices, is ConsolePage.Inventory -> error("Invalid page")
                is ConsolePage.PairRequest -> {
                    val list = DeviceAdministration(session).list()
                    val match = list.pending.single {
                        it.owner.name == page.owner && it.id == page.id && it.requestId == page.request
                    }
                    ConsoleContent.Device(match, list.paired.firstOrNull { it.owner == match.owner && it.id == match.id }, session.methods, session.operatorId)
                }
                is ConsolePage.Report -> ConsoleContent.Report(page.report.read(session))
                is ConsolePage.Approval -> {
                    val review = ApprovalReviewer(session).get(page.ref)
                    if (review is ApprovalReview.Closed) inbox.recordClosed(current, review)
                    ConsoleContent.Approval(review, "approval.resolve" in session.methods)
                }
                is ConsolePage.Question -> ConsoleContent.Question(AgentQuestions(session).get(page.id), "question.resolve" in session.methods)
                is ConsolePage.Device -> {
                    val list = DeviceAdministration(session).list()
                    val rows = if (page.device.requestId != null) list.pending else list.paired + list.nodes
                    val device = rows.first { it.owner == page.device.owner && it.id == page.device.id && it.requestId == page.device.requestId }
                    ConsoleContent.Device(
                        device,
                        list.paired.firstOrNull { it.owner == device.owner && it.id == device.id },
                        session.methods,
                        session.operatorId,
                        device.nodeReference(current, session.operatorId)?.takeIf { NODE_STATUS in session.methods },
                    )
                }
                is ConsolePage.History -> {
                    val payload = session.request("approval.history", buildJsonObject {
                        put("limit", 30)
                        page.cursor?.let { put("cursor", it) }
                    }) as JsonObject
                    val items = payload.getValue("items") as JsonArray
                    ConsoleContent.History(items.map { raw ->
                        val row = raw as JsonObject
                        val display = row.getValue("presentation") as JsonObject
                        val kind = ApprovalKind.entries.single { display["kind"] == JsonPrimitive(it.wireValue) }
                        val title = listOf("title", "commandText").firstNotNullOf { field -> (display[field] as? JsonPrimitive)?.content }
                        title to ApprovalRef((row.getValue("id") as JsonPrimitive).content, kind)
                    }, (payload["nextCursor"] as? JsonPrimitive)?.takeIf { it.isString && it.content != page.cursor }?.content)
                }
            }
        }
    }

    fun openConversation(open: (OperatorTarget) -> Unit) {
        val current = target ?: return
        scope.launch { if (access.currentTarget(account) == current) open(current) }
    }

    fun showPairing(recovery: Boolean = false) {
        discardBootstrap()
        val current = target ?: return
        run {
            check(access.currentTarget(account) == current)
            ConsoleContent.Pair(access.publicIdentity(current), recovery = recovery)
        }
    }

    fun pair(token: String) {
        val mode = content.value as? ConsoleContent.Pair ?: return
        if (token.isBlank() || bootstrap != null) return
        val secret = token.toCharArray()
        bootstrap = secret
        expiry = scope.launch {
            try {
                delay(10 * 60_000L)
                if (bootstrap === secret) {
                    job?.cancel()
                    bootstrap = null
                    mutableContent.value = mode.copy(step = PairingStep.NewCode)
                }
            } finally {
                secret.fill('\u0000')
            }
        }
        submitBootstrap(mode, secret)
    }

    fun continuePairing() {
        val mode = content.value as? ConsoleContent.Pair ?: return
        val secret = bootstrap ?: return
        submitBootstrap(mode, secret)
    }

    fun cancelPairing() {
        val mode = content.value as? ConsoleContent.Pair ?: return
        discardBootstrap()
        mutableContent.value = mode.copy(step = PairingStep.EnterCode)
    }

    private fun submitBootstrap(mode: ConsoleContent.Pair, secret: CharArray) {
        val current = target ?: return
        run {
            if (access.currentTarget(account) != current || access.publicIdentity(current) != mode.identity) {
                discardBootstrap()
                return@run ConsoleContent.MissingTarget
            }
            try {
                if (mode.recovery || !access.isPaired(current)) access.pair(current, secret.concatToString(), mode.recovery)
            } catch (_: OperatorConfirmationRequired) {
                return@run mode.copy(step = PairingStep.Waiting)
            } catch (_: OperatorBootstrapInvalid) {
                discardBootstrap()
                return@run mode.copy(step = PairingStep.NewCode)
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return@run mode.copy(step = PairingStep.Unconfirmed)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@run mode.copy(step = PairingStep.Unconfirmed)
            }
            discardBootstrap()
            load(current, mutablePage.value)
        }
    }

    fun decide(pending: ApprovalReview.Pending, choice: ApprovalDecision) {
        if ((content.value as? ConsoleContent.Approval)?.review != pending || choice !in pending.options) return
        val current = target ?: return
        run {
            reconcile(current, ConsolePage.Approval(pending.ref)) {
                access.withSession(current) { session ->
                    val reviewer = ApprovalReviewer(session)
                    val latest = reviewer.get(pending.ref)
                    val canDecide = "approval.resolve" in session.methods
                    val result = if (canDecide && latest == pending &&
                        pending.expiresAtMillis > System.currentTimeMillis()) {
                            reviewer.resolve(pending, choice)
                        } else {
                            latest
                        }
                    if (result is ApprovalReview.Closed) inbox.recordClosed(current, result)
                    ConsoleContent.Approval(result, canDecide)
                }
            }
        }
    }

    fun answer(question: AgentQuestion, answers: Map<String, List<String>>) {
        if ((content.value as? ConsoleContent.Question)?.question != question) return
        val current = target ?: return
        run {
            reconcile(current, ConsolePage.Question(question.id)) {
                access.withSession(current) { session ->
                    val client = AgentQuestions(session)
                    val latest = client.get(question.id)
                    val canAnswer = "question.resolve" in session.methods
                    val result = if (canAnswer && latest == question && latest.expiresAtMillis > System.currentTimeMillis()) {
                        client.answer(question, answers)
                        client.get(question.id)
                    } else {
                        latest
                    }
                    ConsoleContent.Question(result, canAnswer)
                }
            }
        }
    }

    private suspend fun reconcile(current: OperatorTarget, page: ConsolePage, action: suspend () -> ConsoleContent): ConsoleContent {
        try {
            return action()
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A mutation may already have committed. Open a new link and read the same object once.
        }
        return load(current, page)
    }

    private fun setupOffer(shown: ConsoleContent): SetupOffer? = when (shown) {
        is ConsoleContent.Stock -> shown.owner.takeIf { page.value == ConsolePage.Inventory(false) && NODE_SETUP in shown.methods }
        is ConsoleContent.Devices -> shown.offer.takeIf { page.value == ConsolePage.Devices }
        else -> null
    }

    fun afterSetup(shown: ConsoleContent, issued: NodeReference) {
        if (content.value !== shown) return
        val owner = setupOffer(shown) ?: return
        val current = target?.takeIf { it == owner.target } ?: return
        val attempt = lastAttempt?.takeIf { it.reference == issued && issued.target == current && issued.operator == owner.operator }
        if (shown is ConsoleContent.Devices) {
            lastAttempt = attempt
            run { devices(current, expected = owner.operator) }
        } else {
            lastAttempt = null
            run { inventory(current, expected = owner.operator, returned = attempt?.pending) }
        }
    }

    // Ordinary refresh is read-only. Reopening a review always needs a separate tap.
    fun recheckInventoryLink(shown: ConsoleContent.Stock, resumeReview: Boolean = false) {
        if (mutableContent.value !== shown || mutablePage.value != ConsolePage.Inventory(false) || lastAttempt != null) return
        val pending = shown.link as? InventoryLink.Pending ?: return
        val ref = pending.reference
        if (target != ref.target || shown.owner.target != ref.target || shown.owner.operator != ref.operator) return
        if (resumeReview && (!shown.canResumeReview || !pending.mayResume)) return
        run { inventory(ref.target, expected = ref.operator, returned = pending, resumeReview = resumeReview) }
    }

    // Refresh only the inventory. No pairing, status request, review or write is replayed.
    suspend fun refreshVisibleInventory(shown: ConsoleContent.Stock, browsing: () -> Boolean) {
        fun current() = mutableContent.value === shown && mutablePage.value is ConsolePage.Inventory && browsing()
        if (!current()) return
        val fresh = withTimeoutOrNull(25_000L) {
            inventory(shown.owner.target, shown.owner.operator, shown.notice, shown.link as? InventoryLink.Pending, inventoryOnly = true)
        } ?: ConsoleContent.InventoryUnavailable
        currentCoroutineContext().ensureActive()
        if (current()) mutableContent.value = fresh
    }

    private suspend fun inventory(
        current: OperatorTarget,
        expected: String? = null,
        notice: InventoryNotice? = null,
        returned: InventoryLink.Pending? = null,
        resumeReview: Boolean = false,
        inventoryOnly: Boolean = false,
    ): ConsoleContent {
        suspend fun stillPaired() = access.currentTarget(account) == current && access.isPaired(current)
        return try {
            if (!stillPaired()) return ConsoleContent.InventoryUnavailable
            val stock = access.withSession(current) { session ->
                val operator = session.operatorId
                if (operator.isNullOrBlank() || (expected != null && expected != operator) || LIST_INVENTORY !in session.methods) {
                    return@withSession ConsoleContent.InventoryUnavailable
                }
                val inventory = session.readInventory()
                val ref = returned?.reference
                val link = if (ref == null || ref.target != current || ref.operator != operator || NODE_SETUP !in session.methods) {
                    null
                } else if (inventoryOnly) {
                    // Retain only the reference for a manual check, never the old pairing claim.
                    returned.afterStatus(null)
                } else {
                    if (!stillPaired() || session.operatorId != operator) return@withSession ConsoleContent.InventoryUnavailable
                    if (resumeReview && returned.mayResume && session.personalNodeSetup && NODE_STATUS in session.methods) {
                        try {
                            session.resumeNodeReview(ref)
                        } catch (_: Exception) {
                            // Even a lost response may follow a commit. Never repeat the request.
                            currentCoroutineContext().ensureActive()
                        }
                        if (!stillPaired() || session.operatorId != operator) return@withSession ConsoleContent.InventoryUnavailable
                    }
                    session.readInventoryLink(ref, inventory, returned)
                }
                if (session.operatorId != operator || LIST_INVENTORY !in session.methods) return@withSession ConsoleContent.InventoryUnavailable
                ConsoleContent.Stock(
                    SetupOffer(current, operator, session.pairingRequestScope), session.methods, inventory, notice, link,
                    canUpgrade = !inventory.canAccept && session.canRequestPairingAccess,
                    canResumeReview = link is InventoryLink.Pending && link.mayResume && session.personalNodeSetup &&
                        NODE_SETUP in session.methods && NODE_STATUS in session.methods,
                )
            }
            if (stillPaired()) stock else ConsoleContent.InventoryUnavailable
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (expected == null && failure is OperatorSignInDenied) return ConsoleContent.SignInDenied
            if (expected != null && (returned != null || notice != null)) {
                val retry = returned?.afterStatus(null)
                ConsoleContent.InventoryInterrupted(SetupOffer(current, expected), notice, retry)
            } else {
                ConsoleContent.InventoryUnavailable
            }
        }
    }

    fun updateInventory(shown: ConsoleContent.Stock, edit: InventoryEdit) {
        if (mutableContent.value !== shown || mutablePage.value !is ConsolePage.Inventory) return
        val current = target?.takeIf { it == shown.owner.target } ?: return
        run {
            val notice = try {
                check(access.currentTarget(account) == current && access.isPaired(current))
                access.withSession(current) { session ->
                    check(session.operatorId == shown.owner.operator && UPDATE_INVENTORY in session.methods && LIST_INVENTORY in session.methods)
                    val request = shown.inventory.parameters(edit)
                    check(access.currentTarget(account) == current)
                    val response = session.request(UPDATE_INVENTORY, request)
                    if (response == buildJsonObject { put("ok", true) }) null else InventoryNotice.Unconfirmed
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                when {
                    error !is InventoryUpdateDenied -> InventoryNotice.Unconfirmed
                    edit is InventoryEdit.RemoveSite -> InventoryNotice.SiteRemovalDenied
                    else -> InventoryNotice.ChangeDenied
                }
            }
            // One fresh read even if the acknowledgement was lost. Never repeat the write.
            inventory(current, shown.owner.operator, notice = notice)
        }
    }

    // A profile may have changed since the device list was opened. Recheck before
    // requesting local permissions. Issuing the grant still requires its own live session.
    suspend fun canStartSetup(offer: SetupOffer): Boolean {
        suspend fun current() = setupOffer(content.value) === offer && target == offer.target &&
            access.currentTarget(account) == offer.target && access.isPaired(offer.target)
        return try {
            current() && access.withSession(offer.target) {
                it.operatorId == offer.operator && NODE_SETUP in it.methods
            } && current()
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            false
        }
    }

    suspend fun issueSetup(offer: SetupOffer, peer: SetupPeer): SetupGrant {
        check(setupOffer(content.value) === offer && target == offer.target)
        lastAttempt = SetupAttempt(NodeReference(offer.target, offer.operator, peer.id))
        return access.issueSetup(offer.target, offer.operator, peer)
    }

    suspend fun status(reference: NodeReference): NodeStatus {
        val shown = content.value
        val attempt = lastAttempt
        fun allowed() = content.value === shown && attempt === lastAttempt && target == reference.target && when (shown) {
            is ConsoleContent.Devices -> reference == attempt?.reference && NODE_STATUS in shown.methods &&
                (shown.recent == reference || shown.offer?.operator == reference.operator)
            is ConsoleContent.Stock -> reference == attempt?.reference && shown.owner.operator == reference.operator && NODE_STATUS in shown.methods
            is ConsoleContent.Device -> shown.reference == reference
            else -> false
        }
        if (!allowed()) return NodeStatus.Unknown
        val status = access.readNodeStatus(reference) {
            // A denial invalidates the displayed node. Transient failures still allow manual retries.
            if (allowed() && shown is ConsoleContent.Device && navigation.lastOrNull() == ConsolePage.Devices) {
                if (attempt?.reference == reference) lastAttempt = null
                back()
            }
        }
        if (!allowed()) return NodeStatus.Unknown
        if (shown is ConsoleContent.Stock && attempt != null && status is NodeStatus.Verified) {
            attempt.pending = attempt.pending?.afterStatus(status)
        }
        return status
    }

    private suspend fun devices(current: OperatorTarget, expected: String? = null): ConsoleContent.Devices {
        check(access.currentTarget(account) == current && access.isPaired(current))
        val devices = access.withSession(current) { session ->
            val operator = session.operatorId
            check(expected == null || operator == expected)
            val owner = operator?.takeIf { it.isNotBlank() }?.let { SetupOffer(current, it, session.pairingRequestScope) }
            val list = DeviceAdministration(session).list()
            check(operator == session.operatorId)
            ConsoleContent.Devices(
                list,
                session.methods,
                owner,
                owner != null && session.canRequestPairingAccess,
                lastAttempt?.reference?.takeIf { NODE_STATUS in session.methods && it.target == current && it.operator == operator },
            )
        }
        check(access.currentTarget(account) == current && access.isPaired(current))
        return devices
    }

    fun requestPairingAccess(shown: ConsoleContent) {
        if (content.value !== shown) return
        val current = target ?: return
        val owner = when (shown) {
            is ConsoleContent.Stock -> shown.owner.takeIf {
                shown.canUpgrade && it.target == current && page.value == ConsolePage.Inventory(false)
            } ?: return
            is ConsoleContent.Devices -> shown.owner?.takeIf {
                shown.canUpgrade && it.target == current && page.value == ConsolePage.Devices
            } ?: return
            else -> return
        }
        run(ConsoleContent.WaitingForOwner) {
            try {
                access.withSession(current) { session ->
                    check(session.operatorId == owner.operator && owner.pairingScope != null)
                    check(session.pairingRequestScope == owner.pairingScope)
                    check(access.currentTarget(account) == current && access.isPaired(current))
                    session.requestPairingAccess()
                }
            } catch (_: PairingUpgradeRejected) {
                return@run ConsoleContent.UpgradeRejected
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return@run ConsoleContent.UpgradeUnconfirmed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@run ConsoleContent.UpgradeUnconfirmed
            }
            if (shown is ConsoleContent.Devices) devices(current, expected = owner.operator) else inventory(current, expected = owner.operator)
        }
    }

    fun changeDevice(device: GatewayDevice, operation: DeviceOperation, label: String = "") {
        val shown = content.value as? ConsoleContent.Device ?: return
        if (shown.device !== device) return
        val operator = shown.operatorId?.takeIf { it.isNotBlank() } ?: return
        val current = target ?: return
        run {
            access.withSession(current) { session ->
                check(session.operatorId == operator && access.currentTarget(account) == current && access.isPaired(current))
                val admin = DeviceAdministration(session)
                when (operation) {
                    DeviceOperation.Approve -> admin.decide(device, true)
                    DeviceOperation.Reject -> admin.decide(device, false)
                    DeviceOperation.RevokeNode -> admin.revokeNodeToken(device)
                    DeviceOperation.Remove -> admin.remove(device)
                    DeviceOperation.Rename -> admin.rename(device, label)
                }
            }
            mutablePage.value = ConsolePage.Devices
            devices(current, expected = operator)
        }
    }

    private fun run(waiting: ConsoleContent = ConsoleContent.Loading, operation: suspend () -> ConsoleContent) {
        mutableContent.value = waiting
        job = scope.launch {
            val result = try {
                operation()
            } catch (_: TimeoutCancellationException) {
                ensureActive()
                discardBootstrap()
                ConsoleContent.Unavailable
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                discardBootstrap()
                ConsoleContent.Unavailable
            }
            ensureActive()
            mutableContent.value = result
            // Reports use a short-lived personal session. A later revocation cannot reach this snapshot.
            if (result is ConsoleContent.Report) {
                delay(GATEWAY_SNAPSHOT_MS)
                if (mutableContent.value === result) mutableContent.value = ConsoleContent.ReportExpired
            }
        }
    }
}

internal enum class DeviceOperation { Approve, Reject, Remove, RevokeNode, Rename }

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.os.SystemClock
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

internal enum class ManagementProgress(val label: Int) {
    Working(R.string.management_working),
    Preview(R.string.management_checking),
    AwaitingReply(R.string.management_awaiting_reply),
}

@Composable
internal fun ManagementProgressIndicator(progress: ManagementProgress) {
    CircularProgressIndicator()
    Text(
        text = stringResource(progress.label),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
internal fun ManagementNotice(message: Int?, progress: ManagementProgress?, scroll: ScrollState) {
    // The same column also holds long reviews. Reveal a new result once, before the next actions.
    if (progress != null || message == null) return
    LaunchedEffect(message, scroll) { scroll.scrollTo(0) }
    Text(stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

private sealed interface InboxAction {
    data class Follow(val row: EnrollmentRow) : InboxAction
    data object Refresh : InboxAction
    data object Back : InboxAction
    data class Choice(val row: EnrollmentRow, val decision: EnrollmentDecision) : InboxAction
}

private data class IssuedInvitation(val row: EnrollmentRow, val initial: Boolean)

private data class PendingReview(
    val rows: List<EnrollmentRow>?,
    val canResolve: (EnrollmentRow) -> Boolean,
    val canFollow: (EnrollmentRow) -> Boolean,
    val channelAccountId: String?,
    val scoped: Boolean,
    val choice: CompletableDeferred<InboxAction> = CompletableDeferred(),
)

/** Everything, including confirmation dialogs, is discarded on leaving this screen. */
@Composable
internal fun ManagementScreen(activity: FragmentActivity, account: SessionId, services: AssistantConsoleBindings, section: ManagementSection? = null) {
    val links = remember(services) { services.verifiedLinks() }
    val changes = remember(links, account) { links.managementChanges(account) }
    ManagementSessionBoundary(changes, activity::finish) {
        ManagementContent(activity, account, services, section, links)
    }
}

// The first emission describes the current account, lock and peer. A change invalidates even a page
// whose encrypted request has already finished. Dispose drafts and their coroutine scope together.
@Composable
internal fun ManagementSessionBoundary(changes: Flow<Unit>, close: () -> Unit, content: @Composable () -> Unit) {
    key(changes) {
        var active by remember { mutableStateOf(false) }
        LaunchedEffect(changes) {
            changes.catch { /* Observation failed. Close as for an ended session. */ }.take(2).collect { active = true }
            active = false
            close()
        }
        if (active) content()
    }
}

// Idle results have no live management channel left to report a later revocation.
@Composable
internal fun ManagementSnapshotExpiry(receipt: Any?, expire: () -> Unit) {
    if (receipt != null) {
        LaunchedEffect(receipt) {
            delay(GATEWAY_SNAPSHOT_MS)
            expire()
        }
    }
}

@Composable
private fun ManagementContent(
    activity: FragmentActivity,
    account: SessionId,
    services: AssistantConsoleBindings,
    section: ManagementSection?,
    links: VerifiedOperatorLinks,
) {
    val scope = rememberCoroutineScope()
    val access = remember(services) { services.managementAccess() }
    var progress by remember { mutableStateOf<ManagementProgress?>(null) }
    var offer by remember { mutableStateOf<ManagementOffer?>(null) }
    var setting by remember { mutableStateOf<MessageSetting?>(null) }
    var plan by remember { mutableStateOf<MessageReview?>(null) }
    var status by remember { mutableStateOf<GatewayStatus?>(null) }
    var modelChoice by remember(account) { mutableStateOf<AgentModelChoice?>(null) }
    var rename by remember(account) { mutableStateOf<DirectoryRename?>(null) }
    var assignment by remember(account) { mutableStateOf<AgentAssignment?>(null) }
    var suspension by remember(account) { mutableStateOf<ProfileSuspension?>(null) }
    var deletionReview by remember(account) { mutableStateOf<AgentDeletions?>(null) }
    var retirement by remember(account) { mutableStateOf<AgentRetirement?>(null) }
    var agentImpact by remember(account) { mutableStateOf<AgentImpact?>(null) }
    var profileImpact by remember(account) { mutableStateOf<ProfileImpact?>(null) }
    var overview by remember(account) { mutableStateOf<ManagementDirectory?>(null) }
    var candidateId by remember { mutableStateOf<String?>(null) }
    var retiredId by remember { mutableStateOf<String?>(null) }
    var keyId by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var agentForm by remember { mutableStateOf<PersonalAgentForm?>(null) }
    var agentReceipt by remember(account) { mutableStateOf<AgentReceipt?>(null) }
    var awaitingReceipt by remember(account) { mutableStateOf<AgentProposal?>(null) }
    var form by remember { mutableStateOf<MemberForm?>(null) }
    var issued by remember { mutableStateOf<IssuedInvitation?>(null) }
    var deviceMenu by remember { mutableStateOf<MemberDeviceMenu?>(null) }
    var members by remember { mutableStateOf<MemberSelection?>(null) }
    var nodeList by remember { mutableStateOf<NodeDirectory?>(null) }
    var nodePlan by remember { mutableStateOf<NodeConfirmation?>(null) }
    var siteForm by remember { mutableStateOf<SiteSelection?>(null) }
    var offerForm by remember { mutableStateOf<OfferSelection?>(null) }
    var roles by remember { mutableStateOf<RoleSelection?>(null) }
    var devices by remember { mutableStateOf<DeviceReview?>(null) }
    var pending by remember { mutableStateOf<PendingReview?>(null) }
    var watching by remember { mutableStateOf<InvitationWatch?>(null) }

    var target by remember(account) { mutableStateOf<OperatorTarget?>(null) }
    var removalCheck by remember(account, target, keyId) { mutableStateOf<RemovalCheck?>(null) }
    var removalSample by remember(removalCheck) { mutableStateOf<RemovalSample?>(null) }
    var revocation by remember(account, target, keyId) { mutableStateOf<RevocationCheck?>(null) }
    var modelCheck by remember(account, target, keyId) { mutableStateOf<AgentModelCheck?>(null) }
    var accessCheck by remember(account, target, keyId) { mutableStateOf<MemberAccessCheck?>(null) }
    var suspensionCheck by remember(account, target, keyId) { mutableStateOf<ProfileSuspensionCheck?>(null) }
    var readbacks by remember(account, target, keyId) { mutableStateOf<Map<String, MemberReadback>>(emptyMap()) }
    var receiptKey by remember { mutableStateOf<Any?>(null) }

    var proposal by remember(account, target, keyId) { mutableStateOf<LogoutProposal?>(null) }
    var matrix by remember(account, target, keyId) { mutableStateOf<EnrolAccess?>(null) }

    fun clearResults() {
        proposal = null
        receiptKey = null
        agentReceipt = null
        status = null
        deletionReview = null
        agentImpact = null
        profileImpact = null
        overview = null
        removalSample = null
    }

    val displayed = receiptKey
    ManagementSnapshotExpiry(displayed) {
        if (receiptKey === displayed && progress == null) {
            clearResults()
            rename = null
            if (notice == null) notice = R.string.management_snapshot_expired
        }
    }

    var beforeWrite by remember(account, target, keyId) { mutableStateOf<(() -> Unit)?>(null) }

    fun submitting(ifInterrupted: Int, rememberChange: () -> Unit = {}) {
        progress = ManagementProgress.Working
        beforeWrite = {
            rememberChange()
            progress = ManagementProgress.AwaitingReply
            notice = ifInterrupted
        }
    }

    suspend fun <T> withSession(current: OperatorTarget, action: suspend (AssistantOperatorSession) -> T): T =
        access.withSession(activity, current, beforeWrite = {
            beforeWrite?.invoke()
            beforeWrite = null
        }, action = action)

    fun run(action: suspend () -> Unit) {
        if (progress != null) return
        progress = ManagementProgress.Working
        clearResults()
        issued = null
        notice = null
        scope.launch {
            try {
                action()
                currentCoroutineContext().ensureActive()
                if (overview != null || status != null || agentReceipt != null || deletionReview != null || removalSample != null || issued != null) {
                    receiptKey = Any()
                }
            } catch (failure: Exception) {
                clearResults()
                currentCoroutineContext().ensureActive()
                if (failure is ManagementReviewEnded) {
                    activity.finish()
                } else if (failure is ManagementStartDenied) {
                    offer = offer?.copy(confirmedKey = null)
                    notice = R.string.screen_management_unconfirmed
                } else if (failure is ManagementBiometricFailure) {
                    notice = failure.notice
                } else if (notice == null) {
                    notice = R.string.screen_management_blocked
                }
            } finally {
                beforeWrite = null
                retirement?.approve?.cancel()
                retirement = null
                modelChoice?.select?.cancel()
                modelChoice?.confirm?.cancel()
                modelChoice = null
                assignment?.choose?.cancel()
                assignment?.confirm?.cancel()
                assignment = null
                suspension?.approve?.cancel()
                suspension = null
                rename?.approve?.cancel()
                rename = null
                setting?.select?.cancel()
                plan?.confirm?.cancel()
                setting = null
                plan = null
                agentForm?.draft?.cancel()
                agentForm?.confirm?.cancel()
                agentForm = null
                form?.answer?.cancel()
                form = null
                deviceMenu?.select?.cancel()
                deviceMenu = null
                members?.select?.cancel()
                members = null
                nodeList?.select?.cancel()
                nodeList = null
                nodePlan?.approve?.cancel()
                nodePlan = null
                siteForm?.select?.cancel()
                siteForm = null
                offerForm?.select?.cancel()
                offerForm = null
                roles?.select?.cancel()
                roles = null
                devices?.choice?.cancel()
                devices = null
                watching = null
                pending?.choice?.cancel()
                pending = null
                progress = null
            }
        }
    }

    fun inspectAgent(current: OperatorTarget, snapshot: ManagementDirectory, agent: ManagementDirectory.Agent) {
        if (agentImpact?.agent == agent) {
            agentImpact = null
            return
        }
        run {
            val result = withSession(current) { readAgentImpact(it, agent) }
            currentCoroutineContext().ensureActive()
            overview = snapshot
            agentImpact = result
        }
    }

    fun inspectPerson(
        current: OperatorTarget,
        snapshot: ManagementDirectory,
        person: ManagementDirectory.Person,
        channels: Boolean = false,
    ) {
        val shown = profileImpact?.takeIf { it.person == person }
        if (channels && shown?.personalChannels != null) {
            profileImpact = shown.copy(personalChannels = null)
            return
        }
        if (!channels && shown != null) {
            profileImpact = null
            return
        }
        run {
            val result = withSession(current) { link ->
                val latest = readProfileImpact(link, person)
                if (channels && latest.reservations > 0) latest.withPersonalChannels(link) else latest
            }
            currentCoroutineContext().ensureActive()
            overview = snapshot
            profileImpact = result
        }
    }

    fun assignAgent(current: OperatorTarget, snapshot: ManagementDirectory, person: ManagementDirectory.Person) {
        run {
            withSession(current) { link ->
                val change = AgentAssignment.read(link, person, snapshot.agents)
                assignment = change
                val selected = change.choose.await()
                assignment = null
                if (selected == null) {
                    overview = snapshot
                    return@withSession
                }
                progress = ManagementProgress.Preview
                change.review(selected)
                assignment = change
                if (!change.confirm.await()) {
                    overview = snapshot
                    return@withSession
                }
                assignment = null
                submitting(R.string.assignment_unknown) {
                    accessCheck = MemberAccessCheck.agent(link, person, selected)
                }
                change.apply()
                accessCheck = null
                notice = R.string.assignment_done
                val refreshed = readManagementDirectory(link)
                currentCoroutineContext().ensureActive()
                overview = refreshed
            }
        }
    }

    fun reviewInbox(current: OperatorTarget, person: ManagementDirectory.Person? = null, invitation: EnrollmentRow? = null) {
        val previous = overview
        val details = profileImpact?.copy(personalChannels = null)
        run {
            // Carry only the original receipt. Each action needs a live review on this connection.
            issued = invitation?.let { IssuedInvitation(it, initial = false) }
            withSession(current) { link ->
                val reader = EnrollmentReview(link)
                var focus = invitation
                while (true) {
                    notice = R.string.management_inbox_unavailable
                    val watch = watching
                    val rows = if (watch == null) {
                        reader.load(person, focus)
                    } else {
                        reader.follow(watch.row, watch.stop).also { watching = null }
                    }
                    notice = null
                    if (rows.isEmpty() && focus != null) {
                        issued = null
                        notice = R.string.member_invitation_closed
                        break
                    }
                    val snapshot = PendingReview(
                        rows, reader::canResolve, { person == null && reader.canFollow(it) }, link.channelAccountId,
                        scoped = person != null || focus != null,
                    )
                    pending = snapshot
                    notice = R.string.management_inbox_unavailable
                    val action = reader.awaitCurrent(snapshot.choice) ?: kotlin.run {
                        // Replace the entire review, including a tap concurrent with the check.
                        issued = null
                        val changed = snapshot.copy(rows = null, choice = CompletableDeferred())
                        pending = changed
                        changed.choice.await()
                    }
                    notice = null
                    pending = null
                    val choice = when (action) {
                        is InboxAction.Follow -> {
                            focus = action.row.invitation()
                            watching = InvitationWatch(action.row)
                            continue
                        }
                        InboxAction.Refresh -> continue
                        InboxAction.Back -> {
                            overview = previous
                            profileImpact = details
                            return@withSession
                        }
                        is InboxAction.Choice -> action
                    }
                    submitting(R.string.screen_management_unknown)
                    val result = reader.decide(choice.row, choice.decision)
                    if (result.endsInvitation) issued = null
                    notice = when (result) {
                        EnrollmentResult.Discarded -> R.string.screen_management_discarded
                        EnrollmentResult.Joined -> R.string.screen_management_joined
                        EnrollmentResult.Verified -> R.string.screen_management_verified
                        EnrollmentResult.Failed -> R.string.screen_management_verification_failed
                        EnrollmentResult.Pending -> R.string.screen_management_compared
                        EnrollmentResult.Mismatch -> R.string.screen_management_mismatch_reported
                        EnrollmentResult.Approved -> R.string.screen_management_approved
                        EnrollmentResult.Rejected -> R.string.screen_management_rejected
                        EnrollmentResult.Withdrawn -> R.string.screen_management_withdrawn
                    }
                    break
                }
            }
        }
    }

    fun reviewDevices(current: OperatorTarget, requestsOnly: Boolean = false, person: ManagementDirectory.Person? = null) {
        run {
            withSession(current) { link ->
                if (PERSONAL_DEVICES !in link.methods) {
                    notice = R.string.screen_logins_unavailable
                    return@withSession
                }
                val reader = PersonalDevices(link, person)
                val review = DeviceReview(reader.load(), requestsOnly, scoped = person != null)
                if (review.rows.isEmpty()) {
                    notice = when {
                        requestsOnly -> R.string.pairing_requests_empty
                        person != null -> R.string.profile_logins_empty
                        else -> R.string.screen_logins_empty
                    }
                } else {
                    devices = review
                    var candidate: LogoutProposal? = null
                    val selected = review.awaitDecision { row ->
                        val before = services.matrixAccounts().logoutSnapshot(account)
                        val match = reader.identify(row)
                        candidate = if (before != null && match != null) {
                            LogoutProposal.from(before, match, SystemClock.elapsedRealtime())
                        } else null
                        match
                    }
                    devices = null
                    if (selected != null) {
                        val revoke = selected.action == DeviceAction.Revoke && selected.row.activated
                        submitting(if (revoke) R.string.login_revoke_unknown else R.string.screen_logins_unknown) {
                            if (revoke) revocation = RevocationCheck(selected, link)
                        }
                        reader.decide(selected)
                        if (revocation != null) {
                            val comparison = review.comparison
                            proposal = candidate?.takeIf { comparison?.row === selected.row && comparison.match === it.peer }
                        }
                        revocation = null
                        notice = when (selected.action) {
                            DeviceAction.Revoke -> if (selected.row.activated) R.string.screen_logins_done else R.string.login_withdraw_done
                            DeviceAction.ConfirmChat -> R.string.screen_logins_chat_done
                            DeviceAction.ConfirmAgent -> R.string.device_agent_done
                            DeviceAction.AllowPairing -> R.string.pairing_allowed
                            DeviceAction.DenyPairing -> R.string.pairing_denied
                        }
                    }
                }
                if (person != null) {
                    val refreshed = readManagementDirectory(link)
                    val target = refreshed.people.singleOrNull { it.id == person.id }
                    val details = target?.let { readProfileImpact(link, it) }
                    currentCoroutineContext().ensureActive()
                    overview = refreshed
                    profileImpact = details
                }
            }
        }
    }

    fun reviewSuspension(
        current: OperatorTarget,
        snapshot: ManagementDirectory,
        person: ManagementDirectory.Person,
        changeArchive: Boolean = false,
    ) {
        run {
            withSession(current) { link ->
                val review = ProfileSuspension(person, changeArchive)
                progress = ManagementProgress.Preview
                review.preview(link)
                suspension = review
                if (!review.approve.await()) {
                    overview = snapshot
                    return@withSession
                }
                suspension = null
                submitting(R.string.profile_suspension_check) {
                    suspensionCheck = ProfileSuspensionCheck(link, person)
                }
                if (review.apply(link)) notice = R.string.profile_suspension_saved
            }
        }
    }

    fun chooseAgentModel(current: OperatorTarget, snapshot: ManagementDirectory, agent: ManagementDirectory.Agent) {
        run {
            withSession(current) { link ->
                val choice = AgentModelChoice.read(link, agent)
                modelChoice = choice
                val selected = choice.select.await()
                modelChoice = null
                if (selected == null) {
                    overview = snapshot
                    return@withSession
                }
                progress = ManagementProgress.Preview
                choice.preview(link, selected.ref)
                modelChoice = choice
                if (!choice.confirm.await()) {
                    overview = snapshot
                    return@withSession
                }
                modelChoice = null
                submitting(R.string.agent_model_check) {
                    modelCheck = AgentModelCheck(link, choice)
                }
                choice.apply(link)
                modelCheck = null
                // A config reload retires the role snapshot. Directory refresh needs a fresh proof.
                notice = R.string.agent_model_done
            }
        }
    }

    LaunchedEffect(account) {
        run {
            val current = links.managementTarget(account)
            val operator = current?.let { access.inspect(it) { check(!activity.isFinishing && !activity.isDestroyed) } }
            if (current == null || operator == null) {
                notice = R.string.screen_management_notpaired
                return@run
            }
            offer = operator
            keyId = access.identity(current)?.fingerprint
            candidateId = access.pendingIdentity(current)
            target = current
        }
    }

    val suggestion = proposal
    // Loaded snapshots expire independently. Recheck the page itself only while idle.
    val owner = offer
    val currentTarget = target
    if (progress == null && matrix == null && currentTarget != null && owner?.confirmedKey != null) {
        LaunchedEffect(currentTarget, owner) {
            while (true) {
                delay(GATEWAY_SNAPSHOT_MS)
                val refreshed = try {
                    kotlinx.coroutines.withTimeoutOrNull(25_000L) {
                        access.inspect(currentTarget) { check(!activity.isFinishing && !activity.isDestroyed) }
                    }
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                currentCoroutineContext().ensureActive()
                if (progress != null || offer != owner) break
                if (refreshed != owner) {
                    activity.finish()
                    break
                }
            }
        }
    }
    if (suggestion != null) {
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
            proposal = null
            matrix = null
        }
        LaunchedEffect(suggestion) {
            delay(suggestion.deadline - SystemClock.elapsedRealtime())
            proposal = null
            matrix = null
        }
    }
    matrix?.let { grant ->
        EnrolScreen(account, services.matrixAccounts(), grant, false, suggestion, onRequested = { proposal = null }) { activity.finish() }
        return
    }

    Surface(Modifier.fillMaxSize()) {
        val scroll = rememberScrollState()
        Column(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(scroll).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val currentProgress = progress
            val editing = rename
            val model = modelChoice
            val accessReview = suspension
            val changeAgent = assignment
            val verifyRevocation = revocation
            val followUp = removalCheck
            val removing = retirement
            val reviewing = removing != null || changeAgent != null || accessReview != null || model != null || editing != null ||
                nodeList != null || nodePlan != null || siteForm != null || offerForm != null || members != null || deviceMenu != null ||
                roles != null || pending != null || watching != null || form != null || agentForm != null || devices != null || setting != null || plan != null
            val exit = if (reviewing) R.string.screen_management_end else R.string.screen_assistant_back
            TextButton(onClick = { activity.finish() }) { Text(stringResource(exit)) }
            Text(stringResource(section?.title ?: R.string.screen_management_title), style = ElementTheme.typography.fontHeadingLgBold)
            ManagementNotice(notice, currentProgress, scroll)
            if (currentProgress == null && notice == R.string.screen_logins_done && suggestion != null) {
                TextButton(onClick = {
                    if (SystemClock.elapsedRealtime() < suggestion.deadline) matrix = suggestion.access
                }) { Text(stringResource(R.string.login_proposal_review)) }
            }
            val watch = watching
            val review = pending
            val current = target
            val entry = form
            val setup = agentForm
            val accessList = devices
            val currentSetting = setting
            val preview = plan
            val memberDevices = deviceMenu
            val directory = members
            val change = roles
            val sites = siteForm
            val offers = offerForm
            val nodes = nodeList
            val assigning = nodePlan
            if (removing != null) {
                AgentRetirementFields(removing)
            } else if (changeAgent != null) {
                AgentAssignmentFields(changeAgent)
            } else if (accessReview != null) {
                ProfileSuspensionFields(accessReview)
            } else if (model != null) {
                AgentModelFields(model) {
                    if (model.effect == null) model.select.complete(null) else model.confirm.complete(false)
                }
            } else if (editing != null) {
                DirectoryRenameFields(
                    form = editing,
                    cancel = { rename = null },
                    preview = { next ->
                        run {
                            rename = null
                            progress = ManagementProgress.Preview
                            withSession(current ?: error("No active account")) { link ->
                                editing.preview(link, next)
                                rename = editing
                                if (!editing.approve.await()) return@withSession
                                rename = null
                                submitting(R.string.profile_rename_check)
                                editing.apply(link)
                                if (editing is AgentRename) {
                                    notice = R.string.agent_name_done
                                } else {
                                    notice = R.string.profile_rename_done
                                    val snapshot = readManagementDirectory(link)
                                    currentCoroutineContext().ensureActive()
                                    overview = snapshot
                                }
                            }
                        }
                    },
                )
            } else if (assigning != null) {
                NodeConfirmationFields(assigning)
            } else if (nodes != null) {
                NodeDirectoryFields(nodes)
            } else if (sites != null) {
                SiteSelectionFields(sites)
            } else if (offers != null) {
                OfferSelectionFields(offers)
            } else if (memberDevices != null) {
                MemberDeviceFields(memberDevices)
            } else if (directory != null) {
                MemberSelectionFields(directory)
            } else if (change != null) {
                RoleSelectionFields(change)
            } else if (currentSetting != null) {
                MessageSettingFields(currentSetting)
            } else if (preview != null) {
                MessageSettingConfirmation(preview)
            } else if (accessList != null) {
                PersonalDeviceFields(accessList)
            } else if (setup != null) {
                AgentFields(setup)
            } else if (entry != null) {
                val source = services.matrixAccounts()
                MemberFields(entry, if (source.enabled) MemberDirectory(account, source) else null)
            } else if (watch != null) {
                InvitationWaiting(watch)
            } else if (review != null) {
                if (review.scoped) {
                    TextButton(onClick = { review.choice.complete(InboxAction.Back) }) {
                        Text(stringResource(R.string.screen_assistant_back))
                    }
                }
                InboxReviewContent(review.rows, review.scoped, { review.choice.complete(InboxAction.Refresh) }) { row ->
                    val address = current?.let { InvitationAddress.forPending(row, review.channelAccountId, it) }
                    ReviewRow(row, review.canResolve(row), address, follow = if (review.canFollow(row)) {
                        { review.choice.complete(InboxAction.Follow(row)) }
                    } else null) { action ->
                        review.choice.complete(InboxAction.Choice(row, action))
                    }
                }
            } else if (currentProgress != null) {
                ManagementProgressIndicator(currentProgress)
            } else if (current != null && verifyRevocation != null && keyId != null && keyId == offer?.confirmedKey) {
                RevocationCheckFields(
                    check = {
                        run {
                            notice = R.string.login_revoke_unknown
                            check(access.identity(current)?.fingerprint == keyId)
                            val confirmed = withSession(current) { verifyRevocation.confirmed(it) }
                            currentCoroutineContext().ensureActive()
                            if (confirmed) {
                                revocation = null
                                notice = R.string.screen_logins_done
                            } else {
                                notice = R.string.login_revoke_unconfirmed
                            }
                        }
                    },
                    dismiss = {
                        revocation = null
                        notice = R.string.login_revoke_unconfirmed
                    },
                )
            } else if (current != null && followUp != null) {
                fun refreshRemoval() = run {
                    check(keyId != null && access.identity(current)?.fingerprint == keyId)
                    val sample = withSession(current) { followUp.read(it) }
                    currentCoroutineContext().ensureActive()
                    removalSample = sample
                }
                RemovalCheckFields(
                    agentId = followUp.agentId,
                    sample = removalSample,
                    refresh = if (RemovalCheck.canRead(checkNotNull(offer).methods)) ::refreshRemoval else null,
                    close = {
                        removalCheck = null
                        notice = null
                    },
                )
            } else if (current != null) {
                val offered = checkNotNull(offer)
                val available = offered.sections(keyId)
                val keyOnly = available == setOf(ManagementSection.Key)
                fun show(page: ManagementSection) = page in available && (keyOnly || section == null || section == page)
                if (show(ManagementSection.Key)) {
                    Text(stringResource(R.string.screen_management_local))
                    ManagementField(R.string.screen_management_personal, offered.operatorId)
                }
                val fingerprint = keyId
                if (!keyOnly && section != null && section !in available) {
                    Text(stringResource(R.string.management_missing_action))
                } else if (fingerprint == null) {
                    Button(onClick = { run { keyId = access.prepare(activity, current).fingerprint } }) {
                        Text(stringResource(R.string.screen_management_prepare))
                    }
                } else {
                    if (show(ManagementSection.Key)) {
                        ManagementField(R.string.screen_management_key, fingerprint)
                        ManagementKeyCheck(fingerprint == offered.confirmedKey) {
                            run {
                                access.checkKey(activity, current, offered.operatorId, fingerprint)
                                currentCoroutineContext().ensureActive()
                                offer = offered.copy(confirmedKey = fingerprint)
                                notice = R.string.screen_management_checked
                            }
                        }
                    }
                    agentReceipt?.let { receipt ->
                        val inspect: (() -> Unit)? = if (show(ManagementSection.People) && PersonalAgentSetup.canInspect(offered.methods)) {
                            {
                                run {
                                    val result = withSession(current) { PersonalAgentSetup(it).inspect(receipt) }
                                    currentCoroutineContext().ensureActive()
                                    agentReceipt = receipt
                                    if (result == null) {
                                        notice = R.string.screen_agent_not_visible
                                    } else {
                                        overview = result.first
                                        agentImpact = result.second
                                    }
                                }
                            }
                        } else {
                            null
                        }
                        AgentResult(receipt, inspect)
                    }
                    issued?.let { active ->
                        val row = active.row
                        val address = if (active.initial) InvitationAddress.forPending(row, row.account, current) else null
                        MemberInvitationProgress(row.takeIf { displayed != null }, address, ManagementSection.Requests in available) {
                            reviewInbox(current, invitation = row)
                        }
                    }
                    fun invite(existing: Boolean, prepared: AgentReceipt? = null, person: ManagementDirectory.Person? = null) {
                        val previous = overview
                        val details = profileImpact?.copy(personalChannels = null)
                        run {
                            withSession(current) { link ->
                                val invitation = MemberInvitation(link)
                                val options = invitation.options(existing, person)
                                if (prepared != null) check(invitation.lastSetup == prepared)
                                if (options.isEmpty()) {
                                    notice = when {
                                        person != null -> R.string.screen_member_changed
                                        existing -> R.string.screen_member_existing_empty
                                        else -> R.string.screen_member_unavailable
                                    }
                                    return@withSession
                                }
                                val fields = MemberForm(
                                    invitation.account, options, prepared,
                                    selectedMember = if (person == null) null else options.single(),
                                    lastSetup = invitation.lastSetup,
                                )
                                form = fields
                                val draft = fields.answer.await()
                                if (draft == null) {
                                    if (person != null) {
                                        overview = previous
                                        profileImpact = details
                                    }
                                    return@withSession
                                }
                                form = null
                                val row = try {
                                    invitation.issue(draft) { submitting(R.string.screen_management_unknown) }
                                } catch (_: MemberInvitation.SetupChanged) {
                                    notice = R.string.member_setup_reload
                                    return@withSession
                                }
                                checkNotNull(InvitationAddress.forPending(row, link.channelAccountId, current))
                                issued = IssuedInvitation(row, initial = true)
                                notice = R.string.screen_management_done
                            }
                        }
                    }
                    fun editRoles(targetPerson: ManagementDirectory.Person? = null) {
                        val previous = overview
                        val details = profileImpact?.copy(personalChannels = null)
                        run {
                            withSession(current) { link ->
                                val editor = MemberRoles(link)
                                while (true) {
                                    val list = editor.load(target = targetPerson)
                                    if (list.people.isEmpty()) {
                                        notice = if (targetPerson == null) R.string.screen_member_existing_empty else R.string.screen_member_changed
                                        return@withSession
                                    }
                                    val person = if (targetPerson == null) {
                                        members = list
                                        list.select.await()?.also { members = null } ?: return@withSession
                                    } else {
                                        list.people.single()
                                    }
                                    val options = editor.options(person)
                                    roles = options
                                    val selected = options.select.await()
                                    roles = null
                                    if (selected == null) {
                                        if (targetPerson == null) continue
                                        overview = previous
                                        profileImpact = details
                                        return@withSession
                                    }
                                    val creating = selected === options.newReader
                                    submitting(if (creating) R.string.reader_check else R.string.roles_unknown) {
                                        if (!creating) accessCheck = MemberAccessCheck.role(link, person, selected)
                                    }
                                    editor.apply(selected)
                                    accessCheck = null
                                    notice = if (creating) R.string.reader_saved else R.string.roles_done
                                    break
                                }
                            }
                        }
                    }
                    if (show(ManagementSection.People)) {
                        val actions = peopleActions(offered.methods)
                        val pendingAccess = accessCheck
                        val pendingModel = modelCheck
                        fun recheck(expected: ManagementCheck, clear: () -> Unit) {
                            run {
                                notice = expected.unavailable
                                val result = withSession(current) { expected.read(it) }
                                currentCoroutineContext().ensureActive()
                                clear()
                                notice = result
                            }
                        }
                        if (pendingAccess != null) {
                            ManagementRecheck(pendingAccess, offered.methods) { recheck(pendingAccess) { accessCheck = null } }
                        }
                        if (pendingModel != null) {
                            ManagementRecheck(pendingModel, offered.methods) { recheck(pendingModel) { modelCheck = null } }
                        }
                        suspensionCheck?.let { pending ->
                            ManagementRecheck(pending, offered.methods) { recheck(pending) { suspensionCheck = null } }
                        }
                        val deviceMethods = deviceActions(actions) - readbacks.keys
                        fun editMemberDevices(action: String? = null, targetPerson: ManagementDirectory.Person? = null) {
                            run {
                                withSession(current) { link ->
                                    while (true) {
                                        val person: MemberRole
                                        val method: String
                                        if (targetPerson != null) {
                                            val menu = link.memberDeviceMenu(targetPerson, deviceMethods)
                                            if (menu == null) {
                                                notice = R.string.screen_member_changed
                                                return@withSession
                                            }
                                            deviceMenu = menu
                                            val choice = menu.select.await()
                                            deviceMenu = null
                                            if (choice == null) {
                                                overview = readManagementDirectory(link)
                                                return@withSession
                                            }
                                            check(choice in menu.methods && choice in link.methods)
                                            method = choice
                                            person = menu.person
                                        } else {
                                            method = checkNotNull(action)
                                            val list = MemberRoles(link).load(method)
                                            if (list.people.isEmpty()) {
                                                notice = R.string.offer_no_members
                                                return@withSession
                                            }
                                            members = list
                                            person = list.select.await() ?: return@withSession
                                            members = null
                                        }
                                        if (method == MANAGEMENT_NODES) {
                                            val editor = MemberNodes(link)
                                            notice = R.string.assign_list_unavailable
                                            val options = editor.load(person)
                                            notice = null
                                            nodeList = options
                                            val choice = options.select.await()
                                            nodeList = null
                                            if (choice == null) continue
                                            notice = R.string.assign_unavailable
                                            progress = ManagementProgress.Preview
                                            val proposal = editor.preview(choice)
                                            notice = null
                                            nodePlan = proposal
                                            val confirmed = proposal.approve.await()
                                            nodePlan = null
                                            if (!confirmed) {
                                                progress = ManagementProgress.Working
                                                continue
                                            }
                                            submitting(R.string.assign_unknown) {
                                                readbacks += method to NodeReadback(proposal, link)
                                            }
                                            editor.apply(proposal)
                                            readbacks -= method
                                            notice = when (choice.action) {
                                                NodeAction.Assign -> R.string.assign_added
                                                NodeAction.Withdraw -> R.string.assign_removed
                                                NodeAction.Link -> R.string.binding_added
                                                NodeAction.Unlink -> R.string.binding_removed
                                            }
                                        } else if (method == MANAGEMENT_SITES) {
                                            val editor = MemberSites(link)
                                            notice = R.string.site_unavailable
                                            val options = editor.load(person)
                                            notice = null
                                            siteForm = options
                                            val selected = options.select.await()
                                            siteForm = null
                                            if (selected == null) continue
                                            submitting(R.string.site_unknown) {
                                                readbacks += method to SiteReadback(options, selected, link)
                                            }
                                            editor.apply(selected)
                                            readbacks -= method
                                            notice = selected.action.result
                                        } else {
                                            val editor = MemberOffers(link)
                                            notice = R.string.offer_unavailable
                                            val options = editor.load(person)
                                            notice = null
                                            offerForm = options
                                            val selected = options.select.await()
                                            offerForm = null
                                            if (selected == null) continue
                                            submitting(R.string.offer_unknown) {
                                                readbacks += method to OfferReadback(options, selected, link)
                                            }
                                            editor.apply(selected)
                                            readbacks -= method
                                            notice = if (selected.offered) R.string.offer_removed else R.string.offer_added
                                        }
                                        break
                                    }
                                }
                            }
                        }
                        if (MANAGEMENT_DIRECTORY in actions) {
                            Button(onClick = {
                                run {
                                    val snapshot = withSession(current) { readManagementDirectory(it) }
                                    currentCoroutineContext().ensureActive()
                                    overview = snapshot
                                }
                            }) {
                                Text(stringResource(if (overview == null) R.string.directory_read else R.string.screen_assistant_refresh))
                            }
                            overview?.let { snapshot ->
                                val edit: ((ManagementDirectory.Person) -> Unit)? = if (MANAGEMENT_RENAME in offered.methods) {
                                    { person ->
                                        notice = null
                                        rename = ProfileRename(person)
                                    }
                                } else {
                                    null
                                }
                                val chooseModel: ((ManagementDirectory.Agent) -> Unit)? = if (pendingModel == null && MANAGEMENT_MODEL in offered.methods) {
                                    { agent -> chooseAgentModel(current, snapshot, agent) }
                                } else {
                                    null
                                }
                                val inspect: ((ManagementDirectory.Person) -> Unit)? = if (MANAGEMENT_IMPACT in offered.methods) {
                                    { person -> inspectPerson(current, snapshot, person) }
                                } else {
                                    null
                                }
                                val reviewAccess: ((ManagementDirectory.Person) -> Unit)? = if (MANAGEMENT_SUSPENSION in offered.methods) {
                                    { person -> reviewSuspension(current, snapshot, person) }
                                } else {
                                    null
                                }
                                val reviewAgent: ((ManagementDirectory.Person) -> Unit)? = if (pendingAccess == null && MANAGEMENT_ASSIGNMENT in offered.methods) {
                                    { person -> assignAgent(current, snapshot, person) }
                                } else {
                                    null
                                }
                                DirectoryFields(
                                    snapshot, edit, chooseModel, inspect, profileImpact, reviewAccess, reviewAgent,
                                    inspectAgent = if (inspect == null) null else { agent -> inspectAgent(current, snapshot, agent) },
                                    agentImpact = agentImpact,
                                    inspectChannels = { person -> inspectPerson(current, snapshot, person, channels = true) },
                                    reviewRole = if (pendingAccess == null && MANAGEMENT_ROLE in actions) ::editRoles else null,
                                    reviewDevices = if (deviceMethods.isEmpty()) null else { person -> editMemberDevices(targetPerson = person) },
                                    reviewInbox = if (ManagementSection.Requests in available) {
                                        { person -> reviewInbox(current, person) }
                                    } else {
                                        null
                                    },
                                    inviteMember = if (MemberInvitation.INVITE in actions) {
                                        { person -> invite(existing = true, person = person) }
                                    } else {
                                        null
                                    },
                                    reviewRemoval = if (MANAGEMENT_AGENT_REMOVAL !in offered.methods) null else { agent ->
                                        run {
                                            withSession(current) { link ->
                                                val review = previewAgentRetirement(link, agent)
                                                currentCoroutineContext().ensureActive()
                                                retirement = review
                                                progress = ManagementProgress.Preview
                                                val approved = kotlinx.coroutines.withTimeoutOrNull(60_000L) { review.approve.await() }
                                                retirement = null
                                                if (approved != true) {
                                                    if (approved == null) notice = R.string.screen_retire_expired
                                                    overview = snapshot
                                                    return@withSession
                                                }
                                                val check = RemovalCheck(agent.id, link)
                                                submitting(R.string.screen_retire_check) { removalCheck = check }
                                                if (review.apply(link)) {
                                                    removalCheck = null
                                                    notice = R.string.screen_retire_done
                                                }
                                            }
                                        }
                                    },
                                    renameAgent = if (MANAGEMENT_AGENT_NAME !in offered.methods) null else { agent ->
                                        notice = null
                                        rename = AgentRename(agent)
                                    },
                                    reviewArchive = if (reviewAccess == null) null else { person ->
                                        reviewSuspension(current, snapshot, person, changeArchive = true)
                                    },
                                    reviewLogins = if (PERSONAL_DEVICES !in offered.methods) null else { person ->
                                        reviewDevices(current, person = person)
                                    },
                                )
                            }
                        }
                        if (MemberInvitation.INVITE in actions) {
                            agentReceipt?.takeIf { it.state == AgentReceipt.State.Configured }?.let { receipt ->
                                Button(onClick = { invite(existing = false, prepared = receipt) }) {
                                    Text(stringResource(R.string.screen_agent_assign, receipt.currentName))
                                }
                            }
                            Button(onClick = { invite(existing = false) }) { Text(stringResource(R.string.screen_member_add)) }
                            TextButton(onClick = { invite(existing = true) }) { Text(stringResource(R.string.screen_member_existing)) }
                        }
                        if (PERSONAL_AGENT in actions) TextButton(onClick = {
                            run {
                                val expected = awaitingReceipt
                                val receipt = withSession(current) { link ->
                                    PersonalAgentSetup(link).status(expected)
                                }
                                agentReceipt = receipt
                                if (receipt == null) {
                                    notice = if (expected == null) R.string.screen_agent_empty else R.string.screen_agent_missing
                                } else if (receipt.state == AgentReceipt.State.Configured) {
                                    awaitingReceipt = null
                                }
                            }
                        }) { Text(stringResource(R.string.screen_agent_recheck)) }
                        if (PERSONAL_AGENT in actions && awaitingReceipt == null) TextButton(onClick = {
                            run {
                                withSession(current) { link ->
                                    if (PERSONAL_AGENT !in link.methods) {
                                        notice = R.string.screen_agent_unavailable
                                        return@withSession
                                    }
                                    val service = PersonalAgentSetup(link)
                                    val fields = PersonalAgentForm(service.status())
                                    agentForm = fields
                                    val draft = fields.draft.await() ?: kotlin.run {
                                        agentReceipt = fields.previous
                                        return@withSession
                                    }
                                    val choice = service.preview(draft.name, draft.pairing)
                                    fields.proposal = choice
                                    if (!fields.confirm.await()) return@withSession
                                    agentForm = null
                                    // Publishing the new role can close the management connection before the reply.
                                    submitting(R.string.screen_agent_unknown) {
                                        awaitingReceipt = choice
                                    }
                                    val receipt = service.create(choice)
                                    agentReceipt = receipt
                                    if (receipt.state == AgentReceipt.State.Configured) awaitingReceipt = null
                                    notice = null
                                }
                            }
                        }) { Text(stringResource(R.string.screen_agent_setup)) }
                        if (MANAGEMENT_DIRECTORY in actions && MANAGEMENT_IMPACT in offered.methods) {
                            TextButton(onClick = {
                                run {
                                    val result = withSession(current) { readAgentDeletions(it) }
                                    currentCoroutineContext().ensureActive()
                                    deletionReview = result
                                }
                            }) {
                                Text(stringResource(if (deletionReview == null) R.string.screen_deletions_read else R.string.screen_deletions_refresh))
                            }
                            deletionReview?.let { AgentDeletionFields(it) }
                        }
                        MemberDeviceActions(actions, readbacks, edit = { editMemberDevices(it) }) { expected ->
                            run {
                                val result = withSession(current) {
                                    notice = expected.unavailable
                                    expected.read(it)
                                }
                                readbacks -= expected.method
                                notice = result
                            }
                        }
                        if (pendingAccess == null && MANAGEMENT_ROLE in actions) TextButton(onClick = { editRoles() }) {
                            Text(stringResource(R.string.roles_title))
                        }
                    }
                    if (show(ManagementSection.Requests)) {
                        Button(onClick = { reviewInbox(current) }) { Text(stringResource(R.string.screen_management_requests)) }
                    }
                    val requestsOnly = section == ManagementSection.Requests && ManagementSection.Devices in available
                    if (show(ManagementSection.Devices) || requestsOnly) {
                        Button(onClick = { reviewDevices(current, requestsOnly) }) {
                            Text(stringResource(if (requestsOnly) R.string.pairing_requests else R.string.screen_logins_title))
                        }
                    }
                    if (show(ManagementSection.Gateway)) {
                        Button(onClick = {
                            run {
                                val snapshot = withSession(current) { link -> readGatewayStatus(link) }
                                currentCoroutineContext().ensureActive()
                                status = snapshot
                            }
                        }) {
                            Text(stringResource(if (status == null) R.string.gateway_status_read else R.string.screen_assistant_refresh))
                        }
                        status?.let { GatewayStatusFields(it) }
                    }
                    if (show(ManagementSection.Settings)) {
                        MessageField.entries.forEach { field ->
                            Button(onClick = {
                                run {
                                    notice = withSession(current) { link ->
                                        editMessageSetting(
                                            session = link,
                                            field = field,
                                            select = { row ->
                                                setting = row
                                                row.select.await().also {
                                                    setting = null
                                                    if (it != null) progress = ManagementProgress.Preview
                                                }
                                            },
                                            review = { change ->
                                                plan = change
                                                change.confirm.await().also { plan = null }
                                            },
                                            beforeWrite = { submitting(R.string.reaction_check) },
                                        )
                                    }
                                }
                            }) {
                                Text(stringResource(field.read))
                            }
                        }
                    }
                    if (show(ManagementSection.Key)) {
                        val operator = offered.operatorId
                        val candidate = candidateId
                        retiredId?.let { ManagementField(R.string.screen_rekey_retired, it) }
                        ManagementRecovery(operator, fingerprint, candidate) { decision ->
                            run {
                                notice = R.string.screen_rekey_check
                                try {
                                    access.changeKey(activity, current, operator, fingerprint, candidate, decision)
                                } catch (_: ManagementStartDenied) {
                                    notice = R.string.screen_rekey_denied
                                    return@run
                                }
                                val updated = checkNotNull(access.identity(current)).fingerprint
                                val staged = access.pendingIdentity(current)
                                if (decision == KeyChange.Activate) {
                                    retiredId = fingerprint
                                    offer = offered.copy(confirmedKey = updated)
                                }
                                keyId = updated
                                candidateId = staged
                                notice = if (decision == KeyChange.Discard) R.string.screen_rekey_discarded else null
                            }
                        }
                    }
                }
            }
        }
    }
}

internal val EnrollmentResult.endsInvitation: Boolean
    get() = when (this) {
        EnrollmentResult.Approved, EnrollmentResult.Discarded, EnrollmentResult.Rejected, EnrollmentResult.Withdrawn -> true
        EnrollmentResult.Joined, EnrollmentResult.Verified, EnrollmentResult.Failed, EnrollmentResult.Mismatch, EnrollmentResult.Pending -> false
    }

internal class InvitationWatch(val row: EnrollmentRow, val stop: CompletableDeferred<Unit> = CompletableDeferred())

@Composable
internal fun InboxReviewContent(
    rows: List<EnrollmentRow>?,
    scoped: Boolean,
    refresh: () -> Unit,
    content: @Composable (EnrollmentRow) -> Unit,
) {
    val message = when {
        rows == null -> R.string.management_inbox_changed
        rows.isNotEmpty() -> null
        scoped -> R.string.profile_inbox_empty
        else -> R.string.screen_management_empty
    }
    if (message != null) {
        Text(stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    TextButton(onClick = refresh) { Text(stringResource(R.string.screen_assistant_refresh)) }
    for (row in rows.orEmpty()) {
        key(row.id) {
            HorizontalDivider()
            content(row)
        }
    }
}

@Composable
internal fun InvitationWaiting(watch: InvitationWatch) {
    ManagementField(R.string.screen_management_user, watch.row.sender)
    ManagementField(R.string.screen_management_profile, watch.row.profile)
    Text(stringResource(R.string.screen_invitation_watching), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    TextButton(onClick = { watch.stop.complete(Unit) }) { Text(stringResource(R.string.screen_invitation_stop)) }
}

@Composable
internal fun MemberInvitationProgress(row: EnrollmentRow?, address: InvitationAddress?, canReview: Boolean, review: () -> Unit) {
    if (row != null && address != null) {
        ReviewRow(row, false, address) {}
    } else if (row != null) {
        row.assignment?.let { ManagementField(R.string.screen_member_name, it.displayName) }
        ManagementField(R.string.screen_management_user, row.sender)
    }
    if (canReview) {
        Text(stringResource(R.string.member_invitation_next))
        Button(onClick = review) { Text(stringResource(R.string.member_invitation_continue)) }
    }
}

@Composable
internal fun ManagementKeyCheck(confirmed: Boolean, check: () -> Unit) {
    Text(stringResource(if (confirmed) R.string.screen_management_known else R.string.screen_management_pending))
    Button(onClick = check) { Text(stringResource(R.string.screen_management_check)) }
}

@Composable
internal fun ManagementField(label: Int, value: String) {
    Column {
        Text(stringResource(label), style = ElementTheme.typography.fontBodyMdMedium)
        Text(value)
    }
}

@Composable
private fun ComparisonValues(values: EnrollmentRow.Comparison) {
    ManagementField(R.string.screen_management_device, values.device)
    Text(stringResource(R.string.screen_management_compare_note))
    if (values.symbols.isNotEmpty()) Text(values.symbols.joinToString("  "), style = ElementTheme.typography.fontHeadingLgBold)
    if (values.numbers.isNotEmpty()) Text(values.numbers.joinToString("   "), style = ElementTheme.typography.fontHeadingLgBold)
}

@Composable
internal fun ReviewRow(
    row: EnrollmentRow,
    canResolve: Boolean,
    address: InvitationAddress? = null,
    follow: (() -> Unit)? = null,
    decide: (EnrollmentDecision) -> Unit,
) {
    val applicant = row.applicant
    var choice by remember(row) { mutableStateOf<EnrollmentDecision?>(null) }
    ManagementField(R.string.screen_management_user, row.sender)
    row.room?.comparison?.let { comparison ->
        ManagementField(R.string.screen_management_room, row.room.conversation)
        ComparisonValues(comparison)
        Button(onClick = { choice = EnrollmentDecision.Compare(true) }) { Text(stringResource(R.string.screen_management_match)) }
        TextButton(onClick = { choice = EnrollmentDecision.Compare(false) }) { Text(stringResource(R.string.screen_management_mismatch)) }
    }
    row.assignment?.let {
        ManagementField(R.string.screen_member_name, it.displayName)
        ManagementField(R.string.screen_member_agent, it.agent)
    }
    ManagementField(R.string.screen_management_profile, row.profile)
    row.role?.let { ManagementField(R.string.screen_management_role, it) }
    ManagementField(R.string.screen_management_gateway, row.account)
    ManagementField(R.string.screen_management_expires, DateFormat.getDateTimeInstance().format(Date(row.expiresAt)))
    if (applicant == null) {
        Text(stringResource(R.string.screen_management_waiting))
        if (row.verification != null) {
            ManagementField(R.string.screen_management_device, row.verification.device)
            val message = when (row.verification.status) {
                EnrollmentRow.Status.Pending -> R.string.screen_management_compared
                EnrollmentRow.Status.Complete -> R.string.screen_management_verified
                EnrollmentRow.Status.Failed -> R.string.screen_management_verification_failed
            }
            Text(stringResource(message))
        } else if (row.room == null && row.roomChoices.isEmpty() && row.assignment != null) {
            Text(stringResource(R.string.screen_management_request_hint))
        }
        if (follow != null) {
            Button(onClick = follow) { Text(stringResource(R.string.screen_invitation_follow)) }
        }
        if (address != null) {
            SectionTitle(R.string.screen_invitation_code)
            SelectionContainer { Text(address.encode()) }
        }
    } else {
        ManagementField(R.string.screen_management_device, applicant.device)
        ManagementField(R.string.screen_management_operator, applicant.operator)
        Text(stringResource(R.string.screen_management_verify))
    }
    var scopes by remember(row) { mutableStateOf(if (applicant == null) row.scopes.toSet() else setOf("operator.read")) }
    for (name in row.scopes) {
        val label = scopeLabel(name)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = name in scopes,
                enabled = canResolve && applicant != null && name != "operator.read",
                onCheckedChange = { scopes = if (it) scopes + name else scopes - name },
            )
            Text(stringResource(label))
        }
    }
    if (!canResolve && row.room == null && row.roomChoices.isEmpty()) return
    val negative = if (applicant == null) R.string.screen_management_withdraw else R.string.screen_management_reject
    if (canResolve && applicant != null) {
        Button(onClick = { choice = EnrollmentDecision.Approve(scopes) }) { Text(stringResource(R.string.screen_management_allow)) }
    }
    if (row.roomChoices.isNotEmpty()) {
        Text(stringResource(R.string.screen_management_choose_room))
        row.roomChoices.forEach { offer ->
            TextButton(onClick = { choice = EnrollmentDecision.ChooseRoom(offer) }) { Text(offer.conversation) }
        }
    }
    row.room?.takeIf { it.comparison == null }?.let { offer ->
        ManagementField(R.string.screen_management_room, offer.conversation)
        Button(onClick = { choice = EnrollmentDecision.Join }) { Text(stringResource(R.string.screen_management_join)) }
    }
    if (canResolve) {
        TextButton(onClick = { choice = if (applicant == null) EnrollmentDecision.Revoke else EnrollmentDecision.Reject }) {
            Text(stringResource(negative))
        }
        if (applicant == null && row.discardReviewId != null && row.assignment != null) {
            TextButton(onClick = { choice = EnrollmentDecision.Discard }) {
                Text(stringResource(R.string.screen_management_discard))
            }
        }
    }
    choice?.let { selected ->
        val label = when (selected) {
            is EnrollmentDecision.Compare -> if (selected.matches) R.string.screen_management_match else R.string.screen_management_mismatch
            is EnrollmentDecision.Approve -> R.string.screen_management_allow
            EnrollmentDecision.Discard -> R.string.screen_management_discard
            EnrollmentDecision.Join, is EnrollmentDecision.ChooseRoom -> R.string.screen_management_join
            else -> negative
        }
        AlertDialog(
            onDismissRequest = { choice = null },
            title = { Text(stringResource(label)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ManagementField(R.string.screen_management_profile, row.profile)
                    ManagementField(R.string.screen_management_user, row.sender)
                    if (selected == EnrollmentDecision.Revoke) {
                        Text(stringResource(R.string.screen_management_keep_profile))
                    }
                    if (selected == EnrollmentDecision.Discard) {
                        val target = requireNotNull(row.assignment)
                        ManagementField(R.string.screen_member_name, target.displayName)
                        ManagementField(R.string.screen_member_agent, target.agent)
                        Text(stringResource(R.string.screen_management_discard_note))
                    }
                    if (selected is EnrollmentDecision.Compare) {
                        val room = requireNotNull(row.room)
                        ManagementField(R.string.screen_management_room, room.conversation)
                        ComparisonValues(requireNotNull(room.comparison))
                    }
                    if (selected == EnrollmentDecision.Join || selected is EnrollmentDecision.ChooseRoom) {
                        val room = (selected as? EnrollmentDecision.ChooseRoom)?.offer ?: requireNotNull(row.room)
                        ManagementField(R.string.screen_management_gateway, row.account)
                        ManagementField(R.string.screen_management_room, room.conversation)
                        Text(stringResource(R.string.screen_management_join_note))
                    }
                    applicant?.let { ManagementField(R.string.screen_management_device, it.device) }
                    if (selected is EnrollmentDecision.Approve) {
                        selected.scopes.sorted().forEach { Text(stringResource(scopeLabel(it))) }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    choice = null
                    decide(selected)
                }) {
                    val submit = if (selected == EnrollmentDecision.Discard) R.string.screen_management_remove_profile else R.string.screen_management_submit
                    Text(stringResource(submit))
                }
            },
            dismissButton = { TextButton(onClick = { choice = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

internal fun scopeLabel(name: String) = when (name) {
    "operator.read" -> R.string.screen_management_read
    MatrixOperatorConnection.PERSONAL_PAIRING -> R.string.screen_management_personal_pairing
    "operator.questions" -> R.string.screen_management_questions
    "operator.approvals" -> R.string.screen_management_approvals
    else -> error("Unsupported scope")
}

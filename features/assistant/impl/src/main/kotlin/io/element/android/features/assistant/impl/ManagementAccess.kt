/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.app.KeyguardManager
import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.features.androidtoolbox.api.ManagementKeyPrompt
import io.element.android.features.androidtoolbox.api.OpenClawDeviceAuthStore
import io.element.android.features.androidtoolbox.api.OpenClawDeviceTokenSlot
import io.element.android.features.androidtoolbox.api.OpenClawManagementKeys
import io.element.android.features.androidtoolbox.api.OpenClawOperatorIdentities
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.OperatorPublicIdentity
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.crypto.Cipher

/** Each operation owns a fresh encrypted link to the current verified peer. */
interface VerifiedOperatorLinks {
    fun managementChanges(account: SessionId): Flow<Unit>
    fun needsInvitationSessionVerification(account: SessionId): Flow<Boolean>
    val invitationReturn: InvitationReturn
    suspend fun invitationDevice(account: SessionId): DeviceId
    suspend fun currentTarget(account: SessionId): OperatorTarget?
    suspend fun managementTarget(account: SessionId): OperatorTarget?
    suspend fun open(target: OperatorTarget): MatrixOperatorConnection
    suspend fun createInvitationChat(account: SessionId, peer: UserId, localDevice: DeviceId): RoomId
    suspend fun enrollment(
        account: SessionId,
        peer: UserId,
        device: DeviceId,
        boundRoom: RoomId?,
    ): EnrollmentLink
}

internal data class ManagementOffer(val operatorId: String, val methods: Set<String>, val confirmedKey: String?) {
    fun sections(fingerprint: String?): Set<ManagementSection> =
        if (fingerprint == null || fingerprint != confirmedKey) setOf(ManagementSection.Key) else ManagementSection.available(methods)
}

@SingleIn(AppScope::class)
@Inject
class ManagementAccess(
    private val links: VerifiedOperatorLinks,
    private val identities: OpenClawOperatorIdentities,
    private val keys: OpenClawManagementKeys,
    private val credentials: OpenClawDeviceAuthStore,
    private val lockScreen: LockScreenService,
) {
    private val operations = Mutex()

    // A cached scope only determines whether setup is useful. Authority comes from the gateway.
    private suspend fun eligibleOperator(target: OperatorTarget): String? {
        check(links.managementTarget(target.account) == target)
        val identity = identities.forPeer(target.account.value, target.room.value, target.peer.value, target.device.value)
        val id = identity.loadExisting().getOrThrow()?.deviceId ?: return null
        val slot = OpenClawDeviceTokenSlot(target.device.value, id, "operator")
        val saved = credentials.loadEntry(slot).getOrThrow() ?: return null
        return id.takeIf { "operator.pairing" in saved.scopes }
    }

    internal suspend fun inspect(target: OperatorTarget, foreground: () -> Unit): ManagementOffer? = operations.withLock {
        val id = eligibleOperator(target) ?: return@withLock null
        foreground()
        val confirmed = keys.lastConfirmed(id)?.takeIf { keys.publicIdentity(id)?.deviceId == it }
        val offer = links.open(target).inspectManagement(id, confirmed, foreground)
        check(eligibleOperator(target) == id)
        foreground()
        offer
    }

    private suspend fun operator(target: OperatorTarget): String {
        return checkNotNull(eligibleOperator(target))
    }

    suspend fun identity(target: OperatorTarget): OperatorPublicIdentity? =
        keys.publicIdentity(operator(target))?.let { OperatorPublicIdentity(it.deviceId, it.publicKey) }

    /** Local preparation only. Approval of this public identity requires an independent owner. */
    suspend fun prepare(activity: FragmentActivity, target: OperatorTarget): OperatorPublicIdentity =
        whileUnlocked(activity) { checkCurrent ->
            val id = operator(target)
            val registered = keys.create(id, AndroidManagementPrompt(activity, R.string.screen_management_prepare, checkCurrent))
            checkCurrent()
            check(operator(target) == id)
            OperatorPublicIdentity(registered.deviceId, registered.publicKey)
        }

    internal suspend fun pendingIdentity(target: OperatorTarget) = keys.pendingIdentity(operator(target))?.deviceId

    internal suspend fun changeKey(
        activity: FragmentActivity,
        target: OperatorTarget,
        displayedOperator: String,
        active: String,
        pending: String?,
        decision: KeyChange,
    ) = whileUnlocked(activity) { checkCurrent ->
        suspend fun checkOwner() {
            check(operator(target) == displayedOperator)
            checkCurrent()
        }
        checkOwner()
        fun prompt() = AndroidManagementPrompt(activity, decision.title, checkCurrent)
        when (decision) {
            KeyChange.Prepare -> {
                check(pending == null)
                keys.prepareReplacement(displayedOperator, active, prompt())
            }
            KeyChange.Discard -> keys.discardReplacement(displayedOperator, active, checkNotNull(pending))
            KeyChange.Activate -> {
                keys.activateReplacement(displayedOperator, active, checkNotNull(pending), prompt()) { candidate, sign ->
                    checkOwner()
                    links.open(target).useManagement(candidate, checkCurrent, sign) { checkOwner() }
                    checkOwner()
                }
                keys.noteConfirmation(displayedOperator, pending, accepted = true)
            }
        }
        checkOwner()
    }

    // A user-initiated test performs the normal signed login, with no request for any managed data.
    internal suspend fun checkKey(activity: FragmentActivity, target: OperatorTarget, operatorId: String, fingerprint: String) {
        withSession(activity, target) { session ->
            check(session.operatorId == operatorId)
            keys.noteConfirmation(operatorId, fingerprint, accepted = true)
        }
    }

    suspend fun <T> withSession(
        activity: FragmentActivity,
        target: OperatorTarget,
        beforeWrite: () -> Unit = {},
        action: suspend (AssistantOperatorSession) -> T,
    ): T = whileUnlocked(activity) { checkCurrent ->
        val id = operator(target)
        val registered = checkNotNull(keys.publicIdentity(id))
        val prompt = AndroidManagementPrompt(activity, R.string.screen_management_confirm, checkCurrent)
        try {
            links.open(target).useManagement(
                registered,
                checkCurrent,
                confirmAndSign = { claim -> keys.confirm(id, claim, prompt) },
                confirmChange = { method, params, claim ->
                    val title = managementActionTitle(method, params)
                    keys.confirm(id, claim, AndroidManagementPrompt(activity, title, checkCurrent))
                },
                beforeWrite = beforeWrite,
                action = action,
            )
        } catch (denied: ManagementStartDenied) {
            keys.noteConfirmation(id, registered.deviceId, accepted = false)
            throw denied
        }
    }

    private suspend fun <T> whileUnlocked(activity: FragmentActivity, block: suspend (() -> Unit) -> T): T =
        withContext(Dispatchers.Main.immediate) {
            operations.withLock {
                coroutineScope {
                    val lifetime = coroutineContext.job
                    val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                    val lifecycle = activity.lifecycle
                    lockScreen.awaitInitialLockCheck()
                    val usesLock = lockScreen.isPinSetup().first()
                    fun checkCurrent() {
                        check(lifetime.isActive && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                        check(!activity.isFinishing && !activity.isDestroyed && !keyguard.isDeviceLocked)
                        check(!usesLock || lockScreen.lockState.value == LockScreenLockState.Unlocked)
                    }
                    checkCurrent()
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) lifetime.cancel()
                    }
                    lifecycle.addObserver(observer)
                    val watcher = launch {
                        lockScreen.lockState.first { it != LockScreenLockState.Unlocked && lockScreen.isPinSetup().first() }
                        lifetime.cancel()
                    }
                    try {
                        block(::checkCurrent)
                    } finally {
                        watcher.cancel()
                        lifecycle.removeObserver(observer)
                    }
                }
            }
        }
}

internal class ManagementBiometricFailure(val notice: Int) : IllegalStateException()

internal fun checkManagementBiometrics(status: Int) {
    when (status) {
        BiometricManager.BIOMETRIC_SUCCESS -> Unit
        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> throw ManagementBiometricFailure(R.string.screen_management_bio_setup)
        else -> throw ManagementBiometricFailure(R.string.screen_management_bio_unavailable)
    }
}

internal fun managementPromptError(code: Int): Int = when (code) {
    BiometricPrompt.ERROR_NEGATIVE_BUTTON,
    BiometricPrompt.ERROR_USER_CANCELED,
    BiometricPrompt.ERROR_CANCELED -> R.string.screen_management_bio_cancelled
    BiometricPrompt.ERROR_LOCKOUT,
    BiometricPrompt.ERROR_LOCKOUT_PERMANENT -> R.string.screen_management_bio_locked
    BiometricPrompt.ERROR_NO_BIOMETRICS -> R.string.screen_management_bio_setup
    else -> R.string.screen_management_bio_unavailable
}

private class AndroidManagementPrompt(
    private val activity: FragmentActivity,
    private val title: Int,
    private val checkCurrent: () -> Unit,
) : ManagementKeyPrompt {
    override suspend fun authorize(cipher: Cipher, allowDeviceCredential: Boolean) = withContext(Dispatchers.Main.immediate) {
        checkCurrent()
        val authenticators = if (allowDeviceCredential) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        }
        checkManagementBiometrics(BiometricManager.from(activity).canAuthenticate(authenticators))
        val completion = CompletableDeferred<Boolean>()
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                completion.complete(result.cryptoObject?.cipher === cipher)
            }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                completion.completeExceptionally(ManagementBiometricFailure(managementPromptError(errorCode)))
            }
        }
        val prompt = BiometricPrompt(activity, callback)
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(activity.getString(title))
            .setAllowedAuthenticators(authenticators)
            .apply {
                if (!allowDeviceCredential) setNegativeButtonText(activity.getString(android.R.string.cancel))
            }
            .build()
        try {
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
            check(completion.await())
            checkCurrent()
        } finally {
            if (!completion.isCompleted) prompt.cancelAuthentication()
        }
    }
}

internal fun managementActionTitle(method: String, params: kotlinx.serialization.json.JsonObject): Int = when (method) {
    MANAGEMENT_ASSIGNMENT -> R.string.screen_management_sign_assign
    MANAGEMENT_SUSPENSION -> R.string.screen_management_sign_status
    MANAGEMENT_RENAME -> R.string.screen_management_sign_rename
    MANAGEMENT_AGENT_REMOVAL -> R.string.screen_management_sign_removal
    MANAGEMENT_AGENT_NAME -> R.string.screen_management_sign_agent_name
    MANAGEMENT_MODEL -> R.string.screen_management_sign_model
    MANAGEMENT_SETTINGS -> R.string.screen_management_sign_settings
    MANAGEMENT_ROLE -> R.string.screen_management_sign_role
    MANAGEMENT_OFFERS -> R.string.screen_management_sign_offer
    MANAGEMENT_SITES -> R.string.screen_management_sign_site
    MANAGEMENT_NODES -> R.string.screen_management_sign_node
    PERSONAL_AGENT -> R.string.screen_management_sign_agent
    PERSONAL_DEVICES -> when (params["operation"]) {
        kotlinx.serialization.json.JsonPrimitive("revoke") -> R.string.screen_management_sign_device_revoke
        kotlinx.serialization.json.JsonPrimitive("decidePairing") -> R.string.screen_management_sign_pairing
        else -> R.string.screen_management_sign_chat
    }
    MemberInvitation.INVITE -> R.string.screen_management_sign_invite
    "users.enrollment.join" -> R.string.screen_management_sign_join
    "users.enrollment.verify" -> R.string.screen_management_sign_verify
    "users.enrollment.decide" -> R.string.screen_management_sign_decide
    "users.enrollment.revoke" -> R.string.screen_management_sign_withdraw
    else -> R.string.screen_management_sign_change
}

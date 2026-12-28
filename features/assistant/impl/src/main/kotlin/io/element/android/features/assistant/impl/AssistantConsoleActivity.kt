/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.ApprovalKind
import io.element.android.features.assistant.api.ApprovalRef
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.preferences.api.store.AssistantNavigationState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class AssistantConsoleActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val account = intent.getStringExtra("account")?.let(::SessionId) ?: return finish()
        val ref = intent.getStringExtra("request")?.let { id ->
            val kind = ApprovalKind.entries.singleOrNull { it.wireValue == intent.getStringExtra("kind") } ?: return finish()
            ApprovalRef(id, kind)
        }
        val question = intent.getStringExtra("question")
        val pairing = intent.getStringExtra("pairRequest")
        val binding = if (ref == null && question == null && pairing == null) {
            null
        } else {
            OperatorTarget(
                account,
                RoomId(intent.getStringExtra("room") ?: return finish()),
                UserId(intent.getStringExtra("peer") ?: return finish()),
                DeviceId(intent.getStringExtra("device") ?: return finish()),
            )
        }
        val page = when {
            ref != null -> ConsolePage.Approval(ref)
            question != null -> ConsolePage.Question(question)
            pairing != null -> ConsolePage.PairRequest(
                pairing, intent.getStringExtra("pairOwner") ?: return finish(), intent.getStringExtra("pairDevice") ?: return finish()
            )
            intent.getBooleanExtra("inventory", false) -> ConsolePage.Inventory(intent.getBooleanExtra("sites", false))
            intent.getBooleanExtra("devices", false) -> ConsolePage.Devices
            else -> ConsolePage.Inbox
        }
        val services = bindings<AssistantConsoleBindings>()
        val lock = services.lockScreenService()
        lifecycleScope.launch {
            lock.awaitInitialLockCheck()
            if (lock.lockState.value != LockScreenLockState.Unlocked) return@launch finish()
            if (intent.getBooleanExtra("invitation", false)) {
                setContent {
                    ElementTheme {
                        InvitationScreen(account, services.verifiedLinks(), openChat = { target ->
                            services.conversationOpener().open(this@AssistantConsoleActivity, target)
                            finish()
                        }, back = ::finish)
                    }
                }
            } else if (intent.getBooleanExtra("matrixRegistration", false)) {
                val source = services.matrixAccounts()
                if (!source.enabled) return@launch finish()
                setManagementContent(services, account) { MatrixRegistrationScreen(account, source, ::finish) }
            } else if (intent.getBooleanExtra("matrixGrants", false)) {
                val source = services.matrixAccounts()
                if (!source.enabled || source.grants == null) return@launch finish()
                setManagementContent(services, account) { GrantScreen(account, source, ::finish) }
            } else if (intent.getBooleanExtra("matrixAccounts", false)) {
                val source = services.matrixAccounts()
                if (!source.enabled) return@launch finish()
                setManagementContent(services, account) { MatrixAccountsScreen(account, source, ::finish) }
            } else if (intent.getBooleanExtra("management", false)) {
                val section = intent.getStringExtra("section")?.let { name ->
                    ManagementSection.entries.singleOrNull { it.name == name } ?: return@launch finish()
                }
                setManagementContent(services, account) { ManagementScreen(this@AssistantConsoleActivity, account, services, section) }
            } else {
                val model = AssistantConsoleModel(services.assistantOperator(), services.assistantInbox(), account, binding, page, lifecycleScope)
                model.show()
                setContent {
                    val currentPage by model.page.collectAsState()
                    val content by model.content.collectAsState()
                    val back = {
                        if (!model.back()) finish()
                    }
                    BackHandler(onBack = back)
                    ElementTheme { AssistantConsoleScreen(currentPage, content, model, back) }
                }
            }
            lock.lockState.collect { if (it != LockScreenLockState.Unlocked) finish() }
        }
    }

    private fun setManagementContent(services: AssistantConsoleBindings, account: SessionId, content: @Composable () -> Unit) {
        val navigation = services.workDirectory().navigation(account)
        setContent {
            ManagementVisibility(navigation, ::finish) { ElementTheme { content() } }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) finish()
    }
}

@Composable
internal fun ManagementVisibility(navigation: Flow<AssistantNavigationState>, close: () -> Unit, content: @Composable () -> Unit) {
    key(navigation) {
        val visible by androidx.compose.runtime.remember {
            navigation.map { it.visible }.distinctUntilChanged().catch { emit(false) }
        }.collectAsState(null)
        when (visible) {
            true -> content()
            false -> LaunchedEffect(Unit) { close() }
            null -> Unit
        }
    }
}

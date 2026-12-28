/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Only a navigation hint. Opening management and every sensitive action still authenticate independently. */
@Composable
fun managementEntryVisible(account: SessionId, requireLocalKey: Boolean = false): Boolean {
    if (LocalInspectionMode.current) return false
    val context = LocalContext.current
    val services = remember(context) { context.bindings<AssistantConsoleBindings>() }
    val enabled = key(account, services) {
        val navigation by remember { services.workDirectory().navigation(account) }.collectAsState(null)
        navigation?.visible == true
    }
    if (!enabled) return false
    val sections = managementSections(account, requireLocalKey).orEmpty()
    return if (requireLocalKey) ManagementSection.Requests in sections else sections.isNotEmpty()
}

/** Null while suspended or checking. Only a nonempty result makes management visible. */
@Composable
fun managementSections(account: SessionId, requireLocalKey: Boolean = false): Set<ManagementSection>? {
    if (LocalInspectionMode.current) return emptySet()
    val context = LocalContext.current
    val services = remember(context) { context.bindings<AssistantConsoleBindings>() }
    val links = remember(services) { services.verifiedLinks() }
    val changes = remember(links, account) { links.managementChanges(account) }
    return rememberManagementSections(account, requireLocalKey, changes) { foreground ->
        val target = links.managementTarget(account) ?: return@rememberManagementSections emptySet()
        val access = services.managementAccess()
        val offer = access.inspect(target, foreground) ?: return@rememberManagementSections emptySet()
        val sections = offer.sections(access.identity(target)?.fingerprint)
        if (links.managementTarget(account) != target) emptySet() else sections
    }
}

private val initialCheck = flowOf(Unit)

@Composable
internal fun rememberManagementSections(
    account: SessionId,
    requireLocalKey: Boolean,
    changes: Flow<Unit> = initialCheck,
    probe: suspend (() -> Unit) -> Set<ManagementSection>,
): Set<ManagementSection>? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var visible by remember(account, lifecycle, requireLocalKey, changes) { mutableStateOf<Set<ManagementSection>?>(null) }
    // Clear before waiting for a cancelled transport to finish closing.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { visible = null }
    LaunchedEffect(account, lifecycle, requireLocalKey, changes) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                changes.onEach { visible = null }.collectLatest {
                    observeManagementOffer(lifecycle, probe) { visible = it }
                }
            } catch (cancelled: CancellationException) {
                visible = null
                throw cancelled
            } catch (_: Exception) {
                visible = emptySet()
            }
        }
    }
    return visible
}

private const val RECHECK_MS = 60_000L
private val retryDelays = listOf(5_000L, 15_000L)

internal fun managementRetryDelay(failures: Int): Long = retryDelays.getOrNull(failures) ?: RECHECK_MS

private suspend fun observeManagementOffer(
    lifecycle: Lifecycle,
    probe: suspend (() -> Unit) -> Set<ManagementSection>,
    show: (Set<ManagementSection>) -> Unit,
) {
    val context = currentCoroutineContext()
    fun foreground() {
        context.ensureActive()
        check(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    var failures = 0
    while (true) {
        val offered = try {
            withTimeoutOrNull(25_000L) { probe(::foreground) }
        } catch (_: TimeoutCancellationException) {
            // The transport can time out before the outer deadline.
            null
        } catch (_: IOException) {
            null
        } catch (_: Exception) {
            emptySet()
        }
        context.ensureActive()
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        show(offered.orEmpty())
        when {
            // A late gateway can return while the user stays on Home. Only retry transport failures.
            offered == null -> delay(managementRetryDelay(failures++))
            offered.isEmpty() -> return
            else -> {
                failures = 0
                delay(RECHECK_MS)
            }
        }
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.assistant.impl

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.matrix.api.core.SessionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

data class MatrixBinding(val user: String, val device: String, val loginId: Long)

fun decodeMatrixBinding(body: String, user: String, device: String): MatrixBinding {
    val result = Json.parseToJsonElement(body).jsonObject
    require(result.keys == setOf("user", "device", "login_id"))
    require(result["user"] == JsonPrimitive(user) && result["device"] == JsonPrimitive(device))
    val reference = result.getValue("login_id").jsonPrimitive
    require(!reference.isString && reference.long > 0)
    return MatrixBinding(user, device, reference.long)
}

/** A read-only setup offer never contributes to management visibility or active grants. */
@Composable
fun matrixRegistrationOffered(account: SessionId): Boolean {
    if (LocalInspectionMode.current) return false
    val context = LocalContext.current
    val source = remember(context) { context.bindings<AssistantConsoleBindings>().matrixAccounts() }
    return source.enabled && currentBinding(account, source) != null
}

@Composable
private fun currentBinding(account: SessionId, source: MatrixAccounts, onEnded: () -> Unit = {}): MatrixBinding? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val close by rememberUpdatedState(onEnded)
    val state by lifecycle.currentStateFlow.collectAsState()
    var binding by remember(account, source, lifecycle) { mutableStateOf<MatrixBinding?>(null) }
    LaunchedEffect(account, source, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                source.changes(account).onEach { binding = null }.collectLatest {
                    while (true) {
                        binding = retryMatrixRead(onUnavailable = { binding = null }) { source.binding(account) }
                        if (binding == null) {
                            close()
                            break
                        }
                        delay(30_000)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                binding = null
                close()
            } finally {
                binding = null
            }
        }
    }
    return binding.takeIf { state == Lifecycle.State.RESUMED }
}

@Composable
internal fun MatrixRegistrationScreen(account: SessionId, source: MatrixAccounts, close: () -> Unit) {
    val binding = currentBinding(account, source, onEnded = close)
    RegistrationContent(binding, close) {
        if (binding != null) MatrixKeyPreparation(account, source, binding)
    }
}

@Composable
private fun RegistrationContent(binding: MatrixBinding?, close: () -> Unit, key: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(16.dp)) {
            TextButton(onClick = close) { Text(stringResource(R.string.screen_accounts_close)) }
            Text(stringResource(R.string.screen_matrix_registration), style = androidx.compose.material3.MaterialTheme.typography.titleLarge)
            if (binding == null) {
                Text(stringResource(R.string.screen_matrix_registration_unavailable))
            } else {
                Text(stringResource(R.string.screen_matrix_registration_hint), modifier = Modifier.padding(vertical = 12.dp))
                ManagementField(R.string.screen_matrix_registration_user, binding.user)
                ManagementField(R.string.screen_matrix_registration_device, binding.device)
                ManagementField(R.string.screen_matrix_registration_login, binding.loginId.toString())
                key()
            }
        }
    }
}

@PreviewsDayNight
@Composable
private fun RegistrationPreview() {
    ElementPreview {
        RegistrationContent(MatrixBinding("@owner:example.org", "PHONE", 42), {}) {
            TextButton(onClick = {}) { Text(stringResource(R.string.screen_matrix_key_prepare)) }
        }
    }
}

@PreviewsDayNight
@Composable
private fun UnavailableRegistrationPreview() {
    ElementPreview { RegistrationContent(null, {}) {} }
}

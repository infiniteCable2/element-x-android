/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.login.impl.screens.loginpassword

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.element.android.features.login.impl.R
import io.element.android.libraries.designsystem.components.dialogs.ConfirmationDialog
import io.element.android.libraries.designsystem.components.dialogs.ErrorDialog
import io.element.android.libraries.designsystem.theme.components.TextButton
import io.element.android.libraries.qrcode.MatrixLoginCode
import io.element.android.libraries.qrcode.QrCodeCameraView
import io.element.android.libraries.ui.strings.CommonStrings

@Composable
internal fun ScanLoginCode(state: LoginPasswordState, onStart: () -> Unit) {
    val server = state.accountProvider.friendlyServerName()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var scanning by remember(server) { mutableStateOf(false) }
    var scanned by remember(server) { mutableStateOf<MatrixLoginCode?>(null) }
    var error by remember(server) { mutableStateOf<Int?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) scanning = true else error = R.string.error_login_code_camera
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        scanning = false
        scanned = null
    }
    if (scanning) {
        BackHandler { scanning = false }
        DisposableEffect(Unit) { onDispose { scanning = false } }
        QrCodeCameraView(
            onScanQrCode = { bytes ->
                if (scanning && lifecycle.currentState == Lifecycle.State.RESUMED) {
                    scanning = false
                    scanned = MatrixLoginCode.scan(bytes, server, state.login.text.toString())
                    if (scanned == null) error = R.string.error_login_code_type
                }
            },
            isScanning = true,
            modifier = Modifier.fillMaxWidth().height(220.dp),
        )
        TextButton(text = stringResource(CommonStrings.action_cancel), onClick = { scanning = false })
    } else {
        TextButton(
            text = stringResource(R.string.screen_login_scan_code),
            onClick = {
                onStart()
                state.password.clearText()
                permission.launch(Manifest.permission.CAMERA)
            },
        )
    }
    scanned?.let { code ->
        ConfirmationDialog(
            title = stringResource(R.string.screen_login_scan_confirm),
            content = code.account,
            onSubmitClick = {
                if (scanned === code && lifecycle.currentState == Lifecycle.State.RESUMED) {
                    scanned = null
                    state.eventSink(LoginPasswordEvent.ConfirmScan(code))
                }
            },
            onDismiss = { scanned = null },
            submitText = stringResource(CommonStrings.action_continue),
        )
    }
    error?.let { message ->
        ErrorDialog(
            title = stringResource(CommonStrings.dialog_title_error),
            content = stringResource(message),
            onSubmit = { error = null },
        )
    }
}

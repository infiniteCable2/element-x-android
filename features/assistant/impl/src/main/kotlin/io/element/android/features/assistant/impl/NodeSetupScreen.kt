// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.element.android.compound.theme.ElementTheme
import io.element.android.compound.tokens.generated.CompoundIcons
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Button
import io.element.android.libraries.designsystem.theme.components.IconSource
import io.element.android.libraries.designsystem.theme.components.OutlinedButton
import io.element.android.libraries.designsystem.theme.components.TextButton
import io.element.android.libraries.qrcode.QrCodeCameraView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal enum class SetupStage {
    Choose, Scan, Address, Connecting, Compare, EnterCode, Waiting, Sending, Accepted, Failed, Uncertain, Permission, Nearby, Network,
}

@Composable
internal fun NodeSetupScreen(model: AssistantConsoleModel, offer: SetupOffer, methods: Set<String>, close: (NodeReference?) -> Unit) {
    var ready by remember(model, offer) { mutableStateOf(false) }
    if (!ready) {
        BackHandler { close(null) }
        LaunchedEffect(model, offer) {
            if (model.canStartSetup(offer)) {
                ready = true
            } else {
                close(null)
                model.show()
            }
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var stage by remember { mutableStateOf(SetupStage.Choose) }
    var challenge by remember { mutableStateOf<SetupChallenge?>(null) }
    var pending by remember { mutableStateOf<CompletableDeferred<String>?>(null) }
    var attempt by remember { mutableStateOf<Job?>(null) }
    var issuedFor by remember(offer) { mutableStateOf<NodeReference?>(null) }
    var search by remember { mutableStateOf<SearchState>(SearchState.Searching()) }
    var round by remember { mutableStateOf(0) }
    LaunchedEffect(stage, round) {
        if (stage == SetupStage.Nearby) {
            search = SearchState.Searching()
            searchNearby(nearbyAddresses(context)) { search = it }
        }
    }
    var requested by remember { mutableStateOf(SetupStage.Choose) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        stage = if (result.isNotEmpty() && result.values.all { it }) requested else SetupStage.Permission
    }

    fun connect(input: String) {
        val network = when (stage) {
            SetupStage.Nearby -> (search as? SearchState.Searching)?.networkFor(input) ?: return
            SetupStage.Scan, SetupStage.Address -> null
            else -> return
        }
        val qr = stage == SetupStage.Scan
        stage = SetupStage.Connecting
        attempt = scope.launch {
            var setup: NodeSetup? = null
            try {
                val endpoint = SetupEndpoint.parse(input, qr)
                setup = NodeSetup(endpoint, NodeSetupHttps(endpoint, network?.socketFactory), SystemClock::elapsedRealtime)
                setup.run(approve = {
                    challenge = it
                    stage = if (qr) SetupStage.Compare else SetupStage.EnterCode
                    val decision = CompletableDeferred<String>()
                    pending = decision
                    decision.await()
                }, issue = {
                    stage = SetupStage.Sending
                    issuedFor = NodeReference(offer.target, offer.operator, it.id)
                    model.issueSetup(offer, it)
                })
                stage = SetupStage.Accepted
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                stage = if (setup?.requested == true) SetupStage.Uncertain else SetupStage.Failed
            } finally {
                pending = null
                challenge = null
            }
        }
    }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                stage = when (stage) {
                    SetupStage.Nearby, SetupStage.Scan -> SetupStage.Choose
                    SetupStage.Connecting, SetupStage.Compare, SetupStage.EnterCode, SetupStage.Waiting -> SetupStage.Failed
                    SetupStage.Sending -> SetupStage.Uncertain
                    else -> stage
                }
                challenge = null
                pending = null
                search = SearchState.Searching()
                attempt?.cancel()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            attempt?.cancel()
        }
    }
    val dismiss: () -> Unit = {
        when (stage) {
            SetupStage.Network, SetupStage.Nearby, SetupStage.Address, SetupStage.Scan, SetupStage.Permission -> {
                search = SearchState.Searching()
                stage = SetupStage.Choose
            }
            else -> {
                attempt?.cancel()
                close(issuedFor)
            }
        }
    }
    BackHandler(onBack = dismiss)
    NodeSetupPanel(stage, offer.target.peer.value, challenge, dismiss, search = search, retry = { round++ }, status = {
        val reference = issuedFor
        if (reference != null && NODE_STATUS in methods) {
            NodeStatusPanel(model, reference)
        } else {
            Text(stringResource(R.string.screen_node_unknown))
        }
    }, choose = choose@{ next ->
        if (stage != SetupStage.Choose) return@choose
        if (next == SetupStage.Network) {
            stage = next
            return@choose
        }
        requested = next
        val needed = buildList {
            if (next == SetupStage.Scan) add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) stage = requested else permissions.launch(needed.toTypedArray())
    }, submit = { input ->
        when (stage) {
            SetupStage.Compare, SetupStage.EnterCode -> {
                stage = SetupStage.Waiting
                pending?.complete(input)
                pending = null
            }
            else -> connect(input)
        }
    })
}

@Composable
internal fun NodeSetupPanel(
    stage: SetupStage,
    gateway: String,
    challenge: SetupChallenge?,
    close: () -> Unit,
    choose: (SetupStage) -> Unit,
    submit: (String) -> Unit,
    search: SearchState = SearchState.Searching(),
    retry: () -> Unit = {},
    status: @Composable () -> Unit = {},
) {
    val colors = ElementTheme.colors
    val fonts = ElementTheme.typography
    val wide = Modifier.fillMaxWidth()
    val done = stage in setOf(
        SetupStage.Failed, SetupStage.Uncertain, SetupStage.Accepted, SetupStage.Permission,
        SetupStage.Network, SetupStage.Nearby, SetupStage.Address, SetupStage.Scan,
    )
    Surface(color = colors.bgCanvasDefault, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 20.dp, vertical = 10.dp)) {
            TextButton(stringResource(if (done) R.string.screen_assistant_back else R.string.screen_assistant_pair_cancel), close)
            Text(stringResource(R.string.screen_node_title), Modifier.semantics { heading() }, style = fonts.fontHeadingLgBold)
            key(stage) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Surface(color = colors.bgSubtlePrimary, shape = RoundedCornerShape(16.dp), modifier = wide) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.screen_node_target), color = colors.textSecondary, style = fonts.fontBodySmRegular)
                            Text(gateway, style = fonts.fontBodyLgMedium)
                            challenge?.let {
                                Text(stringResource(R.string.screen_node_fingerprint), color = colors.textSecondary, style = fonts.fontBodySmRegular)
                                SelectionContainer {
                                    Text(it.peer.id.chunked(8).joinToString(" "), fontFamily = FontFamily.Monospace, style = fonts.fontBodySmRegular)
                                }
                            }
                        }
                    }
                    val instruction = when (stage) {
                        SetupStage.Choose -> R.string.screen_node_choose
                        SetupStage.Nearby -> R.string.screen_node_search_help
                        SetupStage.Network -> R.string.screen_node_network_help
                        SetupStage.Scan -> R.string.screen_node_scan_help
                        SetupStage.Address -> R.string.screen_node_address_help
                        SetupStage.Connecting -> R.string.screen_node_connecting
                        SetupStage.Compare -> R.string.screen_node_compare
                        SetupStage.EnterCode -> R.string.screen_node_code_help
                        SetupStage.Waiting -> R.string.screen_node_waiting
                        SetupStage.Sending -> R.string.screen_node_sending
                        SetupStage.Accepted -> R.string.screen_node_handoff
                        SetupStage.Failed -> R.string.screen_node_failed
                        SetupStage.Uncertain -> R.string.screen_node_uncertain
                        SetupStage.Permission -> R.string.screen_node_permission
                    }
                    Text(stringResource(instruction), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = fonts.fontBodyLgRegular)
                    when (stage) {
                        SetupStage.Accepted, SetupStage.Uncertain -> {
                            status()
                            Button(stringResource(R.string.screen_node_close), close, wide)
                        }
                        SetupStage.Nearby -> NearbyPanel(search, submit, retry, close)
                        SetupStage.Network -> SetupNetworkHelp(close)
                        SetupStage.Permission -> Button(stringResource(R.string.screen_node_other), close, wide)
                        SetupStage.Choose -> {
                            Button(stringResource(R.string.screen_node_search), { choose(SetupStage.Nearby) }, wide)
                            OutlinedButton(
                                stringResource(R.string.screen_node_scan), { choose(SetupStage.Scan) }, wide,
                                leadingIcon = IconSource.Vector(CompoundIcons.QrCode()),
                            )
                            OutlinedButton(
                                stringResource(R.string.screen_node_manual), { choose(SetupStage.Address) }, wide,
                                leadingIcon = IconSource.Vector(CompoundIcons.Key()),
                            )
                            TextButton(stringResource(R.string.screen_node_network), { choose(SetupStage.Network) }, wide)
                        }
                        SetupStage.Scan -> QrCodeCameraView(
                            onScanQrCode = { submit(if (it.size <= 180) it.decodeToString() else "") },
                            isScanning = true,
                            modifier = wide.aspectRatio(1f),
                        )
                        SetupStage.Address -> {
                            var address by remember { mutableStateOf("") }
                            OutlinedTextField(
                                address, { address = it.take(21) }, wide, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                                label = { Text(stringResource(R.string.screen_node_address)) },
                                placeholder = { Text("192.168.1.25:8443") },
                            )
                            Button(
                                stringResource(R.string.screen_node_connect), { submit(address) }, wide,
                                enabled = runCatching { SetupEndpoint.parse(address, false) }.isSuccess,
                            )
                        }
                        SetupStage.Compare, SetupStage.EnterCode -> if (challenge != null) {
                            val qr = stage == SetupStage.Compare
                            var input by remember { mutableStateOf("") }
                            if (qr) {
                                Surface(color = colors.bgSubtlePrimary, shape = RoundedCornerShape(16.dp), modifier = wide) {
                                    Text(
                                        challenge.digits.chunked(4).joinToString("  "),
                                        Modifier.padding(16.dp).semantics { contentDescription = challenge.digits.toList().joinToString(" ") },
                                        fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center,
                                        color = colors.textActionAccent, style = fonts.fontHeadingLgBold,
                                    )
                                }
                            } else {
                                OutlinedTextField(
                                    input, { input = it.filter { c -> c in '0'..'9' }.take(8) }, wide,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                    visualTransformation = PasswordVisualTransformation(), singleLine = true,
                                    label = { Text(stringResource(R.string.screen_node_code)) },
                                )
                            }
                            Text(stringResource(R.string.screen_node_rights), style = fonts.fontBodyMdRegular)
                            var seconds by remember { mutableLongStateOf(0L) }
                            LaunchedEffect(challenge) {
                                do {
                                    seconds = ((challenge.deadline - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)
                                    delay(500)
                                } while (seconds > 0)
                            }
                            Text(stringResource(R.string.screen_node_seconds, seconds), color = colors.textSecondary)
                            Button(
                                stringResource(R.string.screen_node_confirm), { submit(if (qr) challenge.digits else input) }, wide,
                                enabled = seconds > 0 && (qr || input.length == 8),
                            )
                        }
                        SetupStage.Connecting, SetupStage.Waiting, SetupStage.Sending -> CircularProgressIndicator()
                        else -> Button(stringResource(R.string.screen_node_close), close, wide)
                    }
                }
            }
        }
    }
}

internal class SetupPreviews : PreviewParameterProvider<SetupStage> {
    override val values = SetupStage.entries.asSequence()
}

@PreviewsDayNight
@Composable
internal fun SetupPreview(@PreviewParameter(SetupPreviews::class) stage: SetupStage) = ElementPreview {
    val peer = SetupPeer("630dcd2966c4336691125448bbb25b4ff412a49c732db2c8abc1b8581bd710dd", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
    val example = if (stage == SetupStage.Compare || stage == SetupStage.EnterCode) SetupChallenge(peer, "17990057", SystemClock.elapsedRealtime() + 90000) else null
    NodeSetupPanel(stage, "@nova:example.org", example, {}, {}, {})
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.core.extensions.runCatchingExceptions
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantOverlayOptions.Action
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal suspend fun Context.showAssistantIdleDot(controller: AssistantVoiceController, onAction: (AssistantChat, Action) -> Unit) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    combine(
        controller.voiceOptions.map { it.overlay.showIdleDot }.distinctUntilChanged(),
        controller.assistantChat,
        controller.windowVisible,
        controller.appLockState,
        dotEnvironmentChanges(),
    ) { enabled, chat, voiceWindow, _, _ ->
        chat?.takeIf { enabled && !voiceWindow && Settings.canDrawOverlays(this) &&
            getSystemService(PowerManager::class.java)?.isInteractive == true && controller.isDeviceUnlocked() }
    }.collectLatest { chat ->
        if (chat == null || !controller.canShowDot(chat)) return@collectLatest
        showDotWindow(controller, chat) { action -> if (controller.canShowDot(chat)) onAction(chat, action) }
    }
}

private fun Context.dotEnvironmentChanges() = callbackFlow {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            trySend(Unit)
        }
    }
    val filter = IntentFilter().apply {
        addAction(Intent.ACTION_SCREEN_ON)
        addAction(Intent.ACTION_SCREEN_OFF)
        addAction(Intent.ACTION_USER_PRESENT)
        addAction(Intent.ACTION_CONFIGURATION_CHANGED)
    }
    ContextCompat.registerReceiver(this@dotEnvironmentChanges, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    val ops = getSystemService(AppOpsManager::class.java)
    val listener = AppOpsManager.OnOpChangedListener { _, _ -> trySend(Unit) }
    runCatching { ops?.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, listener) }
    trySend(Unit)
    awaitClose {
        ops?.stopWatchingMode(listener)
        unregisterReceiver(receiver)
    }
}.conflate()

private suspend fun Context.showDotWindow(
    controller: AssistantVoiceController,
    chat: AssistantChat,
    onAction: suspend (Action) -> Unit,
) = coroutineScope {
    val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@coroutineScope
    val context = createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    val windowManager = context.getSystemService(WindowManager::class.java) ?: return@coroutineScope
    val metrics = windowManager.currentWindowMetrics
    val safe = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
    val density = context.resources.displayMetrics.density
    val size = (assistantDotSize.value * density).roundToInt()
    val margin = (8 * density).roundToInt()
    val travel = IntOffset(
        (metrics.bounds.width() - safe.left - safe.right - size - margin * 2).coerceAtLeast(0),
        (metrics.bounds.height() - safe.top - safe.bottom - size - margin * 2).coerceAtLeast(0),
    )
    val params = WindowManager.LayoutParams(
        size,
        size,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_SECURE,
        PixelFormat.TRANSLUCENT,
    ).apply {
        @Suppress("RtlHardcoded")
        gravity = Gravity.TOP or Gravity.LEFT
        // applyPosition already accounts for bars and cutouts in physical display coordinates.
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    fun applyPosition(offset: IntOffset) {
        params.x = safe.left + margin + offset.x
        params.y = safe.top + margin + offset.y
    }
    applyPosition(controller.dotPosition.offset(travel))
    val owner = SessionViewOwner()
    val view = ComposeView(context).apply {
        setViewTreeLifecycleOwner(owner)
        setViewTreeSavedStateRegistryOwner(owner)
        setContent {
            val avatar by produceState<Bitmap?>(null, chat) {
                value = runCatchingExceptions { controller.loadDotAvatar(chat) }.getOrNull()
            }
            ElementTheme(applySystemBarsUpdate = false) {
                val options = controller.voiceOptions.collectAsState(initial = null).value ?: return@ElementTheme
                fun dispatch(action: Action) {
                    launch { if (Settings.canDrawOverlays(context) && controller.isDeviceUnlocked()) onAction(action) }
                }
                AssistantDot(
                    avatar = avatar,
                    phase = null,
                    actionLabel = stringResource(options.overlay.tap.label()),
                    onTap = { dispatch(options.overlay.tap) },
                    onHold = options.overlay.hold.takeUnless { it == Action.None }?.let { action -> { dispatch(action) } },
                    holdLabel = stringResource(options.overlay.hold.label()),
                    onDragStart = controller.dotPosition::beginDrag,
                    onDrag = { controller.dotPosition.drag(it, travel) },
                )
            }
        }
    }
    var attached = false
    try {
        windowManager.addView(view, params)
        attached = true
        snapshotFlow { controller.dotPosition.offset(travel) }.collect { offset ->
            applyPosition(offset)
            windowManager.updateViewLayout(view, params)
        }
    } catch (_: SecurityException) {
        // The permission may have been revoked between the check and the window update.
    } catch (_: WindowManager.BadTokenException) {
        // The display or window context became unavailable.
    } finally {
        if (attached) runCatching { windowManager.removeViewImmediate(view) }
        view.disposeComposition()
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
    }
}

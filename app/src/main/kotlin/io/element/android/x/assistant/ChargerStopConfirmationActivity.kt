/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.x.R
import io.element.android.x.di.AppBindings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class ChargerStopConfirmationActivity : ComponentActivity() {
    private val app by lazy { bindings<AppBindings>() }
    private val tools by lazy { app.assistantToolSurface() }
    private var request: PendingChargerStop? = null
    @Volatile
    private var resumed = false

    @Volatile
    private var focused = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val token = intent.data?.takeIf { it.scheme == CHARGER_STOP_INTENT_SCHEME }?.schemeSpecificPart
        val pending = tools.chargerStop.value?.takeIf { token != null && token == it.notificationToken && !it.result.isCompleted }
        if (pending == null) {
            finish()
            return
        }
        request = pending
        val lock = app.lockScreenService()
        lifecycleScope.launch {
            lock.awaitInitialLockCheck()
            if (lock.lockState.value != LockScreenLockState.Unlocked || tools.chargerStop.value !== pending || !pending.isCurrent()) {
                tools.expireNotifiedChargerStop(pending)
                finish()
                return@launch
            }
            setContent {
                ElementTheme {
                    Surface {
                        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                            var answered by remember { mutableStateOf(false) }
                            if (answered) {
                                Text(stringResource(R.string.screen_assistant_go_e_stop_checking))
                            } else {
                                ChargerStopPrompt(pending.deviceKey) { approved ->
                                    answered = true
                                    tools.answerNotifiedChargerStop(pending, approved) {
                                        resumed && focused && lock.lockState.value == LockScreenLockState.Unlocked
                                    }
                                }
                            }
                        }
                    }
                }
            }
            tools.chargerStop.first { it !== pending }
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        request?.let(tools::expireNotifiedChargerStop)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focused = hasFocus
    }
}

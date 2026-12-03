/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.libraries.architecture.bindings
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.designsystem.theme.components.TextButton
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.x.R
import io.element.android.x.di.AppBindings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The system opens this screen after the user acts on a private Toolbox notification. */
class AndroidHandoffConfirmationActivity : ComponentActivity() {
    private val app by lazy { bindings<AppBindings>() }
    private val tools by lazy { app.assistantToolSurface() }
    private var request: PendingAndroidHandoff? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val token = intent.data?.takeIf { it.scheme == ANDROID_HANDOFF_INTENT_SCHEME }?.schemeSpecificPart
        val pending = tools.androidHandoff.value?.takeIf { token == it.token && !it.decision.isCompleted }
        if (pending == null) {
            finish()
            return
        }
        request = pending
        val lock = app.lockScreenService()
        lifecycleScope.launch {
            lock.awaitInitialLockCheck()
            if (lock.lockState.value != LockScreenLockState.Unlocked || tools.androidHandoff.value !== pending || !pending.isCurrent()) {
                tools.expireAndroidHandoff(pending)
                finish()
                return@launch
            }
            setContent {
                ElementTheme {
                    var answered by remember { mutableStateOf(false) }
                    AndroidHandoffPrompt(pending.description, answered) { approved ->
                        answered = true
                        tools.answerAndroidHandoff(pending, approved) {
                            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                hasWindowFocus() && lock.lockState.value == LockScreenLockState.Unlocked
                        }
                    }
                }
            }
            tools.androidHandoff.first { it !== pending }
            finish()
        }
    }

    override fun onPause() {
        request?.let(tools::expireAndroidHandoff)
        super.onPause()
    }
}

@Composable
private fun AndroidHandoffPrompt(description: String, answered: Boolean, onAnswer: (Boolean) -> Unit) {
    Surface {
        Column(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = if (answered) stringResource(R.string.screen_assistant_handoff_checking) else
                    stringResource(R.string.screen_assistant_handoff_prompt, description),
            )
            if (!answered) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(text = stringResource(CommonStrings.action_cancel), onClick = { onAnswer(false) })
                    TextButton(text = stringResource(R.string.screen_assistant_handoff_open), onClick = { onAnswer(true) })
                }
            }
        }
    }
}

@PreviewsDayNight
@Composable
private fun AndroidHandoffPromptPreview() = ElementPreview {
    AndroidHandoffPrompt("Route preview", answered = false, onAnswer = {})
}

@PreviewsDayNight
@Composable
private fun AndroidHandoffCheckingPreview() = ElementPreview {
    AndroidHandoffPrompt("Route preview", answered = true, onAnswer = {})
}

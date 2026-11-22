/* SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial. */

package io.element.android.x.assistant

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.element.android.compound.theme.ElementTheme
import io.element.android.libraries.designsystem.preview.ElementPreview
import io.element.android.libraries.designsystem.preview.PreviewsDayNight
import io.element.android.libraries.designsystem.theme.components.Text
import io.element.android.libraries.designsystem.theme.components.TextButton
import io.element.android.libraries.ui.strings.CommonStrings
import io.element.android.x.R

@Composable
internal fun ChargerStopPrompt(deviceKey: String, onAnswer: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(stringResource(R.string.screen_assistant_go_e_stop_prompt, deviceKey), style = ElementTheme.typography.fontBodyMdRegular)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(text = stringResource(CommonStrings.action_cancel), onClick = { onAnswer(false) })
            TextButton(text = stringResource(R.string.screen_assistant_go_e_stop_confirm), onClick = { onAnswer(true) })
        }
    }
}

@PreviewsDayNight
@Composable
private fun ChargerStopPromptPreview() = ElementPreview {
    ChargerStopPrompt(deviceKey = "000123", onAnswer = {})
}

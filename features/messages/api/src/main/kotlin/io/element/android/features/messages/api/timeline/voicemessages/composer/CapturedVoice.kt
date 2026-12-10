// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.api.timeline.voicemessages.composer

import java.io.File

data class CapturedVoice(val file: File, val mime: String, val durationMs: Long, val waveform: List<Float>)

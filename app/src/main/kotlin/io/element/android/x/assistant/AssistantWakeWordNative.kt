/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import androidx.annotation.Keep

@Keep
internal object AssistantWakeWordNative {
    init { System.loadLibrary("wakeprobe") }

    @JvmStatic external fun open(modelPath: String): Long
    @JvmStatic external fun feed(handle: Long, audio: ShortArray, length: Int): Double
    @JvmStatic external fun close(handle: Long)
}

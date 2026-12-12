// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.speech

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/** Main-thread circular buffer. Only the Canvas reading these samples needs to redraw. */
internal class CaptureLevels : AbstractList<Float>() {
    private val samples = FloatArray(128)
    private var written by mutableIntStateOf(0)
    override val size: Int get() = minOf(written, samples.size)

    override fun get(index: Int): Float {
        require(index in indices)
        return samples[(written - size + index) % samples.size]
    }

    fun add(value: Float) {
        if (!value.isFinite()) return
        samples[written % samples.size] = value.coerceIn(0f, 1f)
        written++
    }

    fun reset() {
        written = 0
    }
}

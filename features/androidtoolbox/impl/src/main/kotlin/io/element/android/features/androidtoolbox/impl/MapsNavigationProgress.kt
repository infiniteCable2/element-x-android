/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.Notification
import android.os.Bundle

/** Reported notification bar values, interpreted as metres only for the validated Google Maps source. */
data class MapsNavigationProgress(
    val progressMeters: Int? = null,
    val maxMeters: Int? = null,
    val indeterminate: Boolean? = null,
    val segmentLengthsMeters: List<Int>? = null,
)

internal fun readMapsNavigationProgress(extras: Bundle?): MapsNavigationProgress? {
    extras ?: return null
    val indeterminate = extras.value<Boolean>(Notification.EXTRA_PROGRESS_INDETERMINATE)
    val maxMeters = extras.value<Int>(Notification.EXTRA_PROGRESS_MAX)?.takeIf { it >= 0 }
    val progressMeters = extras.value<Int>(Notification.EXTRA_PROGRESS)?.takeIf { it >= 0 && (maxMeters == null || it <= maxMeters) }
    val segmentLengths = extras.segmentLengths(maxMeters)
    if (progressMeters == null && maxMeters == null && indeterminate == null && segmentLengths == null) return null
    return MapsNavigationProgress(progressMeters, maxMeters, indeterminate, segmentLengths)
}

private fun Bundle.segmentLengths(max: Int?): List<Int>? {
    // The probe observed Android's parcelable ArrayList of segment bundles with an Int named "length".
    val segments = value<ArrayList<*>>("android.progressSegments") ?: return null
    if (segments.size !in 1..MAX_SEGMENTS) return null
    val lengths = segments.map { segment ->
        (segment as? Bundle)?.value<Int>("length")?.takeIf { it > 0 } ?: return null
    }
    return lengths.takeIf { values -> values.sumOf(Int::toLong) <= (max ?: Int.MAX_VALUE).toLong() }
}

@Suppress("DEPRECATION") // The untyped getter distinguishes a missing or wrongly typed value from an explicit zero.
private inline fun <reified T> Bundle.value(key: String): T? = runCatching { get(key) as? T }.getOrNull()

private const val MAX_SEGMENTS = 15

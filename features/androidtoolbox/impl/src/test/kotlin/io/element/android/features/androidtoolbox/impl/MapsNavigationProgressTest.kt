/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.app.Notification
import android.os.Bundle
import android.service.notification.StatusBarNotification
import com.google.common.truth.Truth.assertThat
import io.element.android.tests.testutils.robolectric.RobolectricTest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test

class MapsNavigationProgressTest : RobolectricTest() {
    @Test
    fun `missing fields differ from explicitly reported zero and false`() {
        assertThat(readMapsNavigationProgress(null)).isNull()
        assertThat(readMapsNavigationProgress(Bundle())).isNull()
        assertThat(readMapsNavigationProgress(Bundle().apply { putString(Notification.EXTRA_PROGRESS, null) })).isNull()
        assertThat(readMapsNavigationProgress(Bundle().apply { putInt(Notification.EXTRA_PROGRESS, 0) }))
            .isEqualTo(MapsNavigationProgress(progressMeters = 0))
        assertThat(readMapsNavigationProgress(Bundle().apply { putInt(Notification.EXTRA_PROGRESS_MAX, 0) }))
            .isEqualTo(MapsNavigationProgress(maxMeters = 0))
        assertThat(readMapsNavigationProgress(Bundle().apply { putBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false) }))
            .isEqualTo(MapsNavigationProgress(indeterminate = false))
    }

    @Test
    fun `observed 2 over 351 comes with the two lengths and keeps explicit false`() {
        val extras = Bundle().apply {
            putInt(Notification.EXTRA_PROGRESS, 2)
            putInt(Notification.EXTRA_PROGRESS_MAX, 351)
            putBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
            putParcelableArrayList(SEGMENTS, arrayListOf(segment(2), segment(349)))
        }
        assertThat(readMapsNavigationProgress(extras)).isEqualTo(MapsNavigationProgress(2, 351, false, listOf(2, 349)))
        extras.putBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true)
        assertThat(readMapsNavigationProgress(extras)).isEqualTo(MapsNavigationProgress(2, 351, true, listOf(2, 349)))
    }

    @Test
    fun `invalid types and negative or overshooting values are omitted`() {
        val extras = Bundle().apply {
            putString(Notification.EXTRA_PROGRESS, "0")
            putLong(Notification.EXTRA_PROGRESS_MAX, 351)
            putInt(Notification.EXTRA_PROGRESS_INDETERMINATE, 1)
            putIntArray(SEGMENTS, intArrayOf(2, 349))
        }
        assertThat(readMapsNavigationProgress(extras)).isNull()
        extras.putInt(Notification.EXTRA_PROGRESS, -10)
        extras.putInt(Notification.EXTRA_PROGRESS_MAX, -1)
        assertThat(readMapsNavigationProgress(extras)).isNull()
        extras.putInt(Notification.EXTRA_PROGRESS, 352)
        extras.putInt(Notification.EXTRA_PROGRESS_MAX, 351)
        assertThat(readMapsNavigationProgress(extras)).isEqualTo(MapsNavigationProgress(maxMeters = 351))
    }

    @Test
    fun `invalid segment lists are omitted as a group while separate bar fields survive`() {
        val extras = Bundle().apply {
            putInt(Notification.EXTRA_PROGRESS, 2)
            putInt(Notification.EXTRA_PROGRESS_MAX, 351)
        }
        val wrongLength = Bundle().apply { putString("length", "349") }
        for (segments in listOf(
            arrayListOf(),
            arrayListOf(segment(2), Bundle()),
            arrayListOf(segment(2), wrongLength),
            arrayListOf(segment(0)),
            arrayListOf(segment(-3)),
            arrayListOf(segment(2), segment(350)),
            ArrayList(List(16) { segment(1) }),
        )) {
            extras.putParcelableArrayList(SEGMENTS, segments)
            assertThat(readMapsNavigationProgress(extras)).isEqualTo(MapsNavigationProgress(progressMeters = 2, maxMeters = 351))
        }
        extras.remove(Notification.EXTRA_PROGRESS_MAX)
        extras.putParcelableArrayList(SEGMENTS, arrayListOf(segment(Int.MAX_VALUE), segment(10)))
        assertThat(readMapsNavigationProgress(extras)).isEqualTo(MapsNavigationProgress(progressMeters = 2))
    }

    @Test
    fun `reported segment lengths can be retained without inferring a maximum or a route division`() {
        val extras = Bundle().apply { putParcelableArrayList(SEGMENTS, arrayListOf(segment(2), segment(349))) }
        assertThat(readMapsNavigationProgress(extras)).isEqualTo(MapsNavigationProgress(segmentLengthsMeters = listOf(2, 349)))
        extras.putInt(Notification.EXTRA_PROGRESS_MAX, 400)
        assertThat(readMapsNavigationProgress(extras)).isEqualTo(MapsNavigationProgress(maxMeters = 400, segmentLengthsMeters = listOf(2, 349)))
    }

    @Test
    fun `live callbacks reject a similar but foreign package before touching its notification or key`() {
        val incoming = mockk<StatusBarNotification> {
            every { packageName } returns "$MAPS_PACKAGE.clone"
        }
        val listener = MapsNavigationNotificationListener()
        listener.onNotificationPosted(incoming)
        listener.onNotificationRemoved(incoming)
        verify(exactly = 0) { incoming.notification }
        verify(exactly = 0) { incoming.key }
    }

    private fun segment(length: Int) = Bundle().apply {
        putInt("length", length)
        putInt("colorInt", 123)
        putInt("id", 54)
        putInt("semanticStyle", 0)
    }

    private companion object {
        const val SEGMENTS = "android.progressSegments"
    }
}

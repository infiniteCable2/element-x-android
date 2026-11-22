/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.os.Bundle
import com.google.common.truth.Truth.assertThat
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test

class MapsHistoryActionTypeTest : RobolectricTest() {
    @Test
    fun `only Int extras at the observed key are read and their values are preserved`() {
        val extras = Bundle()
        val key = "android.ongoingActivityNoti.actionType"
        assertThat(readMapsHistoryActionType(null)).isNull()
        assertThat(readMapsHistoryActionType(extras)).isNull()
        extras.putString(key, "7")
        assertThat(readMapsHistoryActionType(extras)).isNull()
        extras.putLong(key, 7L)
        assertThat(readMapsHistoryActionType(extras)).isNull()
        extras.putBoolean(key, true)
        assertThat(readMapsHistoryActionType(extras)).isNull()
        for (value in listOf(0, -7, Int.MIN_VALUE, Int.MAX_VALUE)) {
            extras.putInt(key, value)
            assertThat(readMapsHistoryActionType(extras)).isEqualTo(value)
        }
    }
}

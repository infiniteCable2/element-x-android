/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.app.Application
import android.os.Parcel
import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.tests.testutils.robolectric.RobolectricTest
import org.junit.Test
import org.robolectric.annotation.Config

@Config(application = Application::class)
class AssistantToolboxPageTest : RobolectricTest() {
    @Test
    fun `back returns from individual app settings to its category and from Maps history to Maps`() {
        val clock = AssistantToolboxPage.Category(AndroidToolCapabilities.CLOCK)
        val app = AssistantToolboxPage.App(clock.id, "org.example.timer", "Example timer")
        assertThat(app.parent()).isEqualTo(clock)
        assertThat(clock.parent()).isEqualTo(AssistantToolboxPage.Root)
        assertThat(AssistantToolboxPage.Root.parent()).isNull()
        assertThat(AssistantToolboxPage.MapsHistory.parent()).isEqualTo(AssistantToolboxPage.Category(AndroidToolCapabilities.MAPS))
    }

    @Test
    fun `restoring an app page retains its package and parent category`() {
        val app = AssistantToolboxPage.App(AndroidToolCapabilities.CLOCK, "org.example.timer", "Example timer")
        val parcel = Parcel.obtain()
        try {
            parcel.writeParcelable(app, 0)
            parcel.setDataPosition(0)
            @Suppress("DEPRECATION") // The untyped form also covers Android releases supported below API 33.
            val restored = parcel.readParcelable<AssistantToolboxPage.App>(AssistantToolboxPage.App::class.java.classLoader)
            assertThat(restored).isEqualTo(app)
            assertThat(restored?.parent()).isEqualTo(AssistantToolboxPage.Category(AndroidToolCapabilities.CLOCK))
        } finally {
            parcel.recycle()
        }
    }
}

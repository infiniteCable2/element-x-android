/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class MapsNavigationNotificationsTest {
    private val notifications = MapsNavigationNotifications()
    private val first = MapsNavigationObservation(
        100L, 10L, "Turn right", "15:37", MapsNavigationProgress(2, 351, false, listOf(2, 349)),
    )
    private val second = MapsNavigationObservation(200L, 190L, "Keep left", "15:42")

    @Test
    fun `initial inventory and later events filter package before accessing keys or payloads`() {
        val unrelated = listOf("example.chat", "$MAPS_PACKAGE.clone", "com.google.android.apps.Maps")
        val entries = unrelated.map { Entry(it, ::unexpected, ::unexpected) } + Entry(MAPS_PACKAGE, { "current" }, { first })

        replace(entries)
        assertThat(notifications.snapshot().observation).isEqualTo(first)

        val revision = notifications.snapshot().revision
        unrelated.forEach { name ->
            notifications.posted(name, ::unexpected, ::unexpected)
            notifications.removed(name, ::unexpected)
        }
        assertThat(notifications.snapshot().observation).isEqualTo(first)
        assertThat(notifications.snapshot().revision).isEqualTo(revision)
    }

    @Test
    fun `inventory finds an existing route and each update replaces the old state until removed`() {
        replace(listOf(Entry(MAPS_PACKAGE, { "current" }, { first })))
        val existing = notifications.snapshot()
        assertThat(existing.state).isEqualTo(MapsNavigationSnapshot.State.Observed)
        assertThat(existing.observation).isEqualTo(first)

        notifications.posted(MAPS_PACKAGE, { "current" }, { second })
        val update = notifications.snapshot()
        assertThat(update.observation).isEqualTo(second)
        assertThat(update.revision).isNotEqualTo(existing.revision)
        // Advancing no event cannot age out an active notification. The snapshot takes no clock input.
        assertThat(notifications.snapshot()).isEqualTo(update)
        notifications.removed(MAPS_PACKAGE) { "another" }
        assertThat(notifications.snapshot()).isEqualTo(update)
        notifications.removed(MAPS_PACKAGE) { "current" }
        assertThat(notifications.snapshot().state).isEqualTo(MapsNavigationSnapshot.State.None)
        assertThat(notifications.snapshot().observation).isNull()
    }

    @Test
    fun `revocation invalidates captured data and reconnect needs a fresh inventory`() {
        replace(listOf(Entry(MAPS_PACKAGE, { "current" }, { first })))
        val old = notifications.snapshot()
        notifications.invalidate()
        assertThat(notifications.snapshot().state).isEqualTo(MapsNavigationSnapshot.State.Unknown)
        assertThat(notifications.snapshot().revision).isNotEqualTo(old.revision)
        notifications.posted(MAPS_PACKAGE, ::unexpected, ::unexpected)
        notifications.removed(MAPS_PACKAGE, ::unexpected)

        replace(null)
        assertThat(notifications.snapshot().state).isEqualTo(MapsNavigationSnapshot.State.Unknown)
        notifications.posted(MAPS_PACKAGE, { "current" }, { second })
        assertThat(notifications.snapshot().observation).isEqualTo(second)
        notifications.removed(MAPS_PACKAGE) { "current" }
        assertThat(notifications.snapshot().state).isEqualTo(MapsNavigationSnapshot.State.Unknown)

        replace(emptyList())
        assertThat(notifications.snapshot().state).isEqualTo(MapsNavigationSnapshot.State.None)
    }

    @Test
    fun `a Maps update that no longer matches navigation invalidates just that notification`() {
        replace(listOf(Entry(MAPS_PACKAGE, { "previous" }, { first }), Entry(MAPS_PACKAGE, { "current" }, { second })))
        assertThat(notifications.snapshot().observation).isEqualTo(second)
        notifications.posted(MAPS_PACKAGE, { "current" }, { null })
        assertThat(notifications.snapshot().observation).isEqualTo(first)
        notifications.removed(MAPS_PACKAGE) { "previous" }
        assertThat(notifications.snapshot().state).isEqualTo(MapsNavigationSnapshot.State.None)
    }

    @Test
    fun `only the confirmed manoeuvre and a unique arrival clock time are normalised`() {
        assertThat(normalizeMapsNavigation(5L, 2L, "  In 150 m\n turn right\u202E  ", "47 min · 20 km · 15:37"))
            .isEqualTo(MapsNavigationObservation(5L, 2L, "In 150 m turn right", "15:37"))
        assertThat(normalizeMapsNavigation(8L, 3L, "x".repeat(241), "12:00 to 12:15"))
            .isEqualTo(MapsNavigationObservation(8L, 3L, null, null))
        assertThat(normalizeMapsNavigation(9L, 4L, null, "Arrival 5:32 PM").arrivalTime).isEqualTo("5:32 PM")
    }

    private fun replace(entries: List<Entry>?) = notifications.replaceActive(entries, { it.packageName }, { it.key() }, { it.read() })

    private fun unexpected(): Nothing = error("An untrusted or disabled payload was accessed")

    private data class Entry(val packageName: String, val key: () -> String, val read: () -> MapsNavigationObservation?)
}

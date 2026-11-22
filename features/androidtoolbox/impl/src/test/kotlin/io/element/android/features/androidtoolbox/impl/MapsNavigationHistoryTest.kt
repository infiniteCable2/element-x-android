/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

class MapsNavigationHistoryTest {
    private val entry = MapsNavigationHistoryEntry("Turn right", "16:03", null, 12L, 10L)

    @Test
    fun `foreign packages cannot access keys or payloads on initial sync or events`() = runTest {
        val history = MapsNavigationHistory(backgroundScope) { testScheduler.currentTime }
        val foreignPackages = listOf("example.chat", "$MAPS_PACKAGE.clone", "com.google.android.apps.Maps")
        val input = foreignPackages.map { Incoming(it, ::unexpected, ::unexpected) } + Incoming(MAPS_PACKAGE, { "route" }, { entry })
        history.start(input, Incoming::packageName, { it.key() }, { it.read() })
        foreignPackages.forEach { name ->
            history.posted(name, ::unexpected, ::unexpected)
            history.removed(name, ::unexpected)
        }
        assertThat(history.entries.value).containsExactly(entry)
    }

    @Test
    fun `timestamp changes are ignored and actionType only changes including absence are kept`() = runTest {
        val history = MapsNavigationHistory(backgroundScope) { testScheduler.currentTime }
        history.startEmpty()
        history.posted(MAPS_PACKAGE, { "route" }) { entry }
        val firstPublished = history.entries.value
        val firstExpiry = backgroundScope.coroutineContext.job.children.single()
        history.posted(MAPS_PACKAGE, { "route" }) { entry.copy(observedAtMs = 32L, notificationPostedAtMs = 31L) }
        assertThat(history.entries.value).isSameInstanceAs(firstPublished)
        assertThat(backgroundScope.coroutineContext.job.children.single()).isSameInstanceAs(firstExpiry)
        val raw = entry.copy(actionType = -47, observedAtMs = 42L, notificationPostedAtMs = 32L)
        history.posted(MAPS_PACKAGE, { "route" }) { raw }
        val missing = raw.copy(actionType = null, observedAtMs = 51L, notificationPostedAtMs = 44L)
        history.posted(MAPS_PACKAGE, { "route" }) { missing }
        assertThat(history.entries.value).containsExactly(entry, raw, missing).inOrder()
    }

    @Test
    fun `progress fields alone are enough to record a change`() = runTest {
        val history = MapsNavigationHistory(backgroundScope) { testScheduler.currentTime }
        history.startEmpty()
        val progress = MapsNavigationProgress(2, 351, false, listOf(2, 349))
        val first = entry.copy(progress = progress)
        val moved = entry.copy(progress = progress.copy(progressMeters = 4))
        val indeterminate = moved.copy(progress = moved.progress?.copy(indeterminate = true))
        val changedSegments = indeterminate.copy(progress = indeterminate.progress?.copy(segmentLengthsMeters = listOf(349, 2)))
        for (observation in listOf(first, first.copy(observedAtMs = 99L), moved, indeterminate, changedSegments)) {
            history.posted(MAPS_PACKAGE, { "route" }) { observation }
        }
        assertThat(history.entries.value).containsExactly(first, moved, indeterminate, changedSegments).inOrder()
    }

    @Test
    fun `ring buffer retains exactly the newest 100 changes`() = runTest {
        val history = MapsNavigationHistory(backgroundScope) { testScheduler.currentTime }
        history.startEmpty()
        repeat(112) { type -> history.posted(MAPS_PACKAGE, { "route" }) { entry.copy(actionType = type) } }
        assertThat(history.entries.value.map { it.actionType }).containsExactlyElementsIn(12..111).inOrder()
    }

    @Test
    fun `entry expiry uses monotonic time and duplicates do not extend it`() = runTest {
        val history = MapsNavigationHistory(backgroundScope) { testScheduler.currentTime }
        history.startEmpty()
        history.posted(MAPS_PACKAGE, { "route" }) { entry.copy(observedAtMs = Long.MAX_VALUE) }
        runCurrent()
        advanceTimeBy(29 * 60_000L)
        history.posted(MAPS_PACKAGE, { "route" }) { entry.copy(observedAtMs = 100L) }
        assertThat(history.entries.value).hasSize(1)
        advanceTimeBy(60_000L)
        runCurrent()
        assertThat(history.entries.value).isEmpty()
        history.posted(MAPS_PACKAGE, { "route" }) { entry.copy(observedAtMs = 131L) }
        assertThat(history.entries.value).isEmpty()
        val changed = entry.copy(progress = MapsNavigationProgress(progressMeters = 0), observedAtMs = 132L)
        history.posted(MAPS_PACKAGE, { "route" }) { changed }
        assertThat(history.entries.value).containsExactly(changed)
    }

    @Test
    fun `an expired oldest entry is pruned even if a new event duplicates the latest entry`() = runTest {
        var monotonicOffset = 0L
        val history = MapsNavigationHistory(backgroundScope) { testScheduler.currentTime + monotonicOffset }
        history.startEmpty()
        history.posted(MAPS_PACKAGE, { "route" }) { entry }
        monotonicOffset += 60_000L
        val next = entry.copy(instruction = "Keep left")
        history.posted(MAPS_PACKAGE, { "route" }) { next }
        monotonicOffset += 29 * 60_000L
        history.posted(MAPS_PACKAGE, { "route" }) { next.copy(observedAtMs = 300L) }
        assertThat(history.entries.value).containsExactly(next)
    }

    @Test
    fun `only loss or replacement of the tracked navigation clears its entries`() = runTest {
        val history = MapsNavigationHistory(backgroundScope) { testScheduler.currentTime }
        history.startEmpty()
        history.posted(MAPS_PACKAGE, { "route" }) { entry }
        history.removed(MAPS_PACKAGE) { "another" }
        assertThat(history.entries.value).containsExactly(entry)
        history.removed(MAPS_PACKAGE) { "route" }
        assertThat(history.entries.value).isEmpty()

        history.posted(MAPS_PACKAGE, { "route" }) { entry }
        val another = entry.copy(instruction = "Turn left")
        history.posted(MAPS_PACKAGE, { "next route" }) { another }
        assertThat(history.entries.value).containsExactly(another)
        history.posted(MAPS_PACKAGE, { "next route" }) { null }
        assertThat(history.entries.value).isEmpty()
    }

    @Test
    fun `turn off or disconnect discards entries and blocks reading until restarted`() = runTest {
        val history = MapsNavigationHistory(backgroundScope) { testScheduler.currentTime }
        history.posted(MAPS_PACKAGE, ::unexpected, ::unexpected)
        history.startEmpty()
        history.posted(MAPS_PACKAGE, { "route" }) { entry }
        history.stop()
        assertThat(history.entries.value).isEmpty()
        history.posted(MAPS_PACKAGE, ::unexpected, ::unexpected)
        history.removed(MAPS_PACKAGE, ::unexpected)
        history.startEmpty()
        assertThat(history.entries.value).isEmpty()
    }

    private fun MapsNavigationHistory.startEmpty() = start(emptyList<Incoming>(), Incoming::packageName, { it.key() }, { it.read() })

    private fun unexpected(): Nothing = error("An unrelated or disabled notification's metadata or payload was read")

    private data class Incoming(val packageName: String, val key: () -> String, val read: () -> MapsNavigationHistoryEntry?)
}

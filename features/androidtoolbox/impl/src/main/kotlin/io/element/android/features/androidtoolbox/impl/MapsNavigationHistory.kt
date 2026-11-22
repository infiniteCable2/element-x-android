/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.security.MessageDigest

data class MapsNavigationHistoryEntry(
    val instruction: String?,
    val arrivalTime: String?,
    val actionType: Int?,
    val observedAtMs: Long,
    val notificationPostedAtMs: Long,
    val progress: MapsNavigationProgress? = null,
)

/** A local buffer for the currently tracked Maps notification. Route contents never leave this process. */
internal class MapsNavigationHistory(private val scope: CoroutineScope, private val elapsedTimeMs: () -> Long) {
    private val buffer = ArrayDeque<TimedEntry>(MAX_ENTRIES)
    private val mutableEntries = MutableStateFlow<List<MapsNavigationHistoryEntry>>(emptyList())
    val entries = mutableEntries.asStateFlow()
    private var watching = false
    private var trackedKey: String? = null
    private var expiredValuesDigest: ByteArray? = null
    private var expiryJob: Job? = null

    @Synchronized
    fun <T> start(notifications: Iterable<T>?, packageName: (T) -> String, key: (T) -> String, read: (T) -> MapsNavigationHistoryEntry?) {
        clearRoute()
        watching = true
        var newest: Pair<String, MapsNavigationHistoryEntry>? = null
        for (notification in notifications ?: emptyList()) {
            if (packageName(notification) != MAPS_PACKAGE) continue
            val candidate = read(notification) ?: continue
            val previous = newest?.second
            if (previous == null || candidate.notificationPostedAtMs > previous.notificationPostedAtMs) {
                newest = key(notification) to candidate
            }
        }
        newest?.let { (id, entry) -> update(id, entry) }
    }

    @Synchronized
    fun posted(packageName: String, key: () -> String, read: () -> MapsNavigationHistoryEntry?) {
        if (!watching || packageName != MAPS_PACKAGE) return
        val id = key()
        val entry = read()
        if (entry != null) update(id, entry) else if (trackedKey == id) clearRoute()
    }

    @Synchronized
    fun removed(packageName: String, key: () -> String) {
        if (watching && packageName == MAPS_PACKAGE && key() == trackedKey) clearRoute()
    }

    @Synchronized
    fun stop() {
        watching = false
        clearRoute()
    }

    @Synchronized
    fun clearRoute() {
        trackedKey = null
        expiredValuesDigest = null
        buffer.clear()
        expiryJob?.cancel()
        expiryJob = null
        mutableEntries.value = emptyList()
    }

    @Synchronized
    fun expire() {
        prune(elapsedTimeMs())
        publishAndSchedule()
    }

    private fun update(id: String, entry: MapsNavigationHistoryEntry) {
        if (trackedKey != id) {
            clearRoute()
            trackedKey = id
        }
        val now = elapsedTimeMs()
        val expired = prune(now)
        val unchanged = buffer.lastOrNull()?.entry?.let { previous ->
            previous.instruction == entry.instruction && previous.arrivalTime == entry.arrivalTime && previous.actionType == entry.actionType &&
                previous.progress == entry.progress
        } ?: (expiredValuesDigest?.contentEquals(entry.valuesDigest()) == true)
        if (unchanged) {
            if (expired) publishAndSchedule()
            return
        }
        expiredValuesDigest = null
        if (buffer.size == MAX_ENTRIES) buffer.removeFirst()
        buffer.addLast(TimedEntry(now, entry))
        publishAndSchedule()
    }

    private fun prune(now: Long): Boolean {
        val size = buffer.size
        while (buffer.firstOrNull()?.let { now - it.addedAtMs >= RETENTION_MS } == true) {
            val expired = buffer.removeFirst().entry
            if (buffer.isEmpty()) expiredValuesDigest = expired.valuesDigest()
        }
        return size != buffer.size
    }

    private fun publishAndSchedule() {
        mutableEntries.value = buffer.map { it.entry }
        expiryJob?.cancel()
        expiryJob = buffer.firstOrNull()?.let { oldest ->
            scope.launch {
                delay(RETENTION_MS - (elapsedTimeMs() - oldest.addedAtMs))
                expire()
            }
        }
    }

    private data class TimedEntry(val addedAtMs: Long, val entry: MapsNavigationHistoryEntry)

    private companion object {
        const val MAX_ENTRIES = 100
        const val RETENTION_MS = 30 * 60_000L
    }
}

/** Continue suppressing identical events after expiry without keeping a readable copy of the expired fields. */
private fun MapsNavigationHistoryEntry.valuesDigest(): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    val length = ByteBuffer.allocate(Int.SIZE_BYTES)
    val fields = listOf(
        instruction, arrivalTime, actionType?.toString(), progress?.progressMeters?.toString(), progress?.maxMeters?.toString(),
        progress?.indeterminate?.toString(), progress?.segmentLengthsMeters?.joinToString(","),
    )
    for (field in fields) {
        val bytes = field?.toByteArray()
        digest.update(length.putInt(0, bytes?.size ?: -1).array())
        bytes?.let(digest::update)
    }
    return digest.digest()
}

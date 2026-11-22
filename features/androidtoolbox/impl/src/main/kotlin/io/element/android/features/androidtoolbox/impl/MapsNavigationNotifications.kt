/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

/** The listener owns the metadata and payload getters. The payload is read only after checking the package. */
internal class MapsNavigationNotifications {
    private val active = mutableMapOf<String, MapsNavigationObservation>()
    private var watching = false
    private var inventoryComplete = false
    private var revision = 0L

    @Synchronized
    fun <T> replaceActive(
        notifications: Iterable<T>?,
        packageName: (T) -> String,
        key: (T) -> String,
        read: (T) -> MapsNavigationObservation?,
    ) {
        active.clear()
        watching = true
        inventoryComplete = notifications != null
        for (notification in notifications ?: emptyList()) {
            if (packageName(notification) == MAPS_PACKAGE) update(key(notification), read(notification))
        }
        revision++
    }

    @Synchronized
    fun posted(packageName: String, key: () -> String, read: () -> MapsNavigationObservation?) {
        if (!watching || packageName != MAPS_PACKAGE) return
        update(key(), read())
    }

    @Synchronized
    fun removed(packageName: String, key: () -> String) {
        if (!watching || packageName != MAPS_PACKAGE) return
        if (active.remove(key()) != null) revision++
    }

    @Synchronized
    fun invalidate() {
        if (!watching) return
        active.clear()
        watching = false
        inventoryComplete = false
        revision++
    }

    @Synchronized
    fun snapshot(): MapsNavigationSnapshot {
        val observation = active.values.maxWithOrNull(compareBy(MapsNavigationObservation::observedAtMs, MapsNavigationObservation::notificationPostedAtMs))
        val state = when {
            observation != null -> MapsNavigationSnapshot.State.Observed
            inventoryComplete -> MapsNavigationSnapshot.State.None
            else -> MapsNavigationSnapshot.State.Unknown
        }
        return MapsNavigationSnapshot(state, observation, revision)
    }

    private fun update(key: String, observation: MapsNavigationObservation?) {
        val previous = active.remove(key)
        if (observation != null) active[key] = observation
        if (previous != null || observation != null) revision++
    }
}

internal data class MapsNavigationObservation(
    val observedAtMs: Long,
    val notificationPostedAtMs: Long,
    val instruction: String?,
    val arrivalTime: String?,
    val progress: MapsNavigationProgress? = null,
)

internal data class MapsNavigationSnapshot(
    val state: State,
    val observation: MapsNavigationObservation?,
    val revision: Long,
) {
    enum class State(val wireValue: String) {
        Observed("observed"),
        None("none"),
        Unknown("unknown"),
    }
}

private val clockTime = Regex("""(?i)(?<![\p{L}\p{N}:])(?:[01]?\d|2[0-3]):[0-5]\d(?:\s?[ap]\.?m\.?)?(?![\p{L}\p{N}:])""")
private val unsafeText = Regex("""[\p{Cc}\p{Cf}]""")
private val whitespace = Regex("""\s+""")

/** Only the two standard text fields confirmed in the navigation probe are interpreted. */
internal fun normalizeMapsNavigation(
    observedAtMs: Long,
    notificationPostedAtMs: Long,
    title: CharSequence?,
    subText: CharSequence?,
    progress: MapsNavigationProgress? = null,
) = MapsNavigationObservation(
    observedAtMs = observedAtMs,
    notificationPostedAtMs = notificationPostedAtMs,
    instruction = title.normalized(),
    arrivalTime = subText.normalized()?.let { clockTime.findAll(it).singleOrNull()?.value },
    progress = progress,
)

private fun CharSequence?.normalized(): String? = this?.takeIf { it.length <= 240 }
    ?.toString()?.replace(unsafeText, " ")?.replace(whitespace, " ")?.trim()?.takeIf { it.isNotEmpty() }

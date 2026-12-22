// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.api

import kotlinx.coroutines.flow.Flow

/** Personal work is a read-only projection of an authorised Matrix device link. */
interface PersonalWork {
    val work: Flow<WorkView>
}

enum class WorkSource { MATRIX, SESSION, SUBAGENT, MEDIA, CRON, DEVELOPMENT, TALK }

enum class JobStatus {
    WAITING, RUNNING, NEEDS_INPUT, SCHEDULED, COMPLETED, FAILED, CANCELLED, UNKNOWN, JOINED;

    val ended get() = this == COMPLETED || this == FAILED || this == CANCELLED
    val current get() = this == RUNNING || this == WAITING || this == NEEDS_INPUT
}

data class PersonalJob(
    val id: String,
    val source: WorkSource,
    val status: JobStatus,
    val parent: String? = null,
    val event: String? = null,
    val thread: String? = null,
    val title: String? = null,
    val started: Long? = null,
    val updated: Long? = null,
    val next: Long? = null,
    val confirmed: Boolean = true,
) {
    val active get() = confirmed && status.current
}

data class WorkView(
    val available: Boolean = false,
    val fresh: Boolean = false,
    val complete: Boolean = false,
    val jobs: List<PersonalJob> = emptyList(),
    val generation: String? = null,
    val subscription: String? = null,
) {
    fun inChat(thread: String?) = jobs.filter { it.thread == thread && it.source == WorkSource.MATRIX && it.event != null }
    fun disconnected() = copy(fresh = false, jobs = jobs.map { it.copy(confirmed = false) })
}

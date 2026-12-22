// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.messages.impl.timeline.activity

import com.google.common.truth.Truth.assertThat
import io.element.android.features.assistant.api.JobStatus
import io.element.android.features.assistant.api.PersonalJob
import io.element.android.features.assistant.api.WorkSource
import io.element.android.features.assistant.api.WorkView
import org.junit.Test

class ChatWorkTest {
    private val job = PersonalJob("a", WorkSource.MATRIX, JobStatus.RUNNING, event = "\$first")
    private val second = job.copy(id = "b", event = "\$second", status = JobStatus.WAITING)
    private val phase = ProgressPhase(PhaseId("\$first", "a", 1), null, 1, WorkState.RUNNING, emptyList(), cancellable = true)
    private fun view(vararg items: PersonalJob) = WorkView(true, true, true, items.toList())

    @Test
    fun commentKeepsTheStripWithoutReusingOldStop() {
        val live = view(job)
        assertThat(currentJobs(live, null, listOf(phase), emptySet()).single().stoppable).isTrue()
        val between = currentJobs(live, null, emptyList(), emptySet()).single()
        assertThat(between.stoppable).isFalse()
        val next = phase.copy(id = phase.id.copy(phase = 2), after = "\$comment")
        assertThat(currentJobs(live, null, listOf(next), emptySet()).single().phase).isEqualTo(next)
    }

    @Test
    fun steerReplacesWaitingAndNeverAddsASecondStop() {
        val other = phase.copy(id = PhaseId("\$second", "b", 1))
        val live = listOf(phase, other)
        assertThat(currentJobs(view(job, second), null, live, emptySet())).hasSize(2)
        val adopted = second.copy(parent = "a", status = JobStatus.JOINED)
        assertThat(currentJobs(view(job, adopted), null, live, emptySet()).single().turn).isEqualTo("a")
        assertThat(currentJobs(view(job, second), null, live, setOf("a")).single().turn).isEqualTo("b")
    }

    @Test
    fun roomThreadTalkAndUnknownSessionStaySeparate() {
        val thread = second.copy(thread = "\$root")
        val view = view(job, thread, second.copy(source = WorkSource.TALK), second.copy(source = WorkSource.SESSION))
        assertThat(currentJobs(view, null, emptyList(), emptySet()).single().job).isEqualTo(job)
        assertThat(currentJobs(view, "\$root", emptyList(), emptySet()).single().job).isEqualTo(thread)
        assertThat(currentJobs(view, "\$foreign", emptyList(), emptySet())).isEmpty()
        assertThat(currentJobs(view.disconnected(), null, listOf(phase), emptySet()).single().stoppable).isFalse()
    }

    @Test
    fun noCrossEventAttributionOrStopFromInventory() {
        assertThat(currentJobs(view(job), null, listOf(phase.copy(id = phase.id.copy(request = "\$wrong"))), emptySet()).single().phase).isNull()
        assertThat(currentJobs(view(job.copy(status = JobStatus.COMPLETED)), null, listOf(phase), emptySet())).isEmpty()
        assertThat(currentJobs(WorkView(), null, listOf(phase), emptySet()).single().phase).isEqualTo(phase)
    }
}

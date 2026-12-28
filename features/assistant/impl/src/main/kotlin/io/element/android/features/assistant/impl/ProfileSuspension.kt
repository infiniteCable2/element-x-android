/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val MANAGEMENT_SUSPENSION = "users.management.suspension"

internal fun ManagementDirectory.Person.canReviewSuspension() =
    canSuspend && !owner && !self && !pending && source == "assigned" && assigned != null && role == assigned &&
        !all && agents?.size == 1 && more == 0

internal fun ProfileImpact.readyForArchive() = person.suspended && !person.archived &&
    issued == 0 && connections == 0 && enrollment == ProfileImpact.Enrollment(0, 0, 0, 0)

internal class ProfileSuspension(val person: ManagementDirectory.Person, val changeArchive: Boolean = false) {
    var impact: ProfileImpact? = null
        private set
    var otherProfiles: Int? = null
        private set
    var issued: Int? = null
        private set
    val approve = CompletableDeferred<Boolean>()
    private var reviewId: String? = null
    private var reviewedOn: AssistantOperatorSession? = null

    suspend fun preview(link: AssistantOperatorSession) {
        check(person.canReviewSuspension() && MANAGEMENT_SUSPENSION in link.methods && reviewedOn == null)
        check(if (changeArchive) person.suspended else !person.archived)
        val fields = buildJsonObject {
            put("profileId", person.id)
            put("updatedAt", person.updatedAt)
            put("suspended", changeArchive || !person.suspended)
            if (changeArchive) put("archived", !person.archived)
        }
        val response = link.request(MANAGEMENT_SUSPENSION, buildJsonObject {
            put("operation", "preview")
            fields.forEach { (key, value) -> put(key, value) }
        }) as JsonObject
        val id = response.identifier("reviewId")
        check(ENROLLMENT_REVIEW_ID.matches(id))
        check(response.identifier("effect") in setOf("live", "reload"))
        val credentials = if (person.suspended && !changeArchive) response.count("issued") else null
        val summary = if (changeArchive) {
            val current = parseProfileImpact(response.getValue("impact") as JsonObject, person)
            check(person.archived || current.readyForArchive())
            otherProfiles = response.count("otherProfiles")
            impact = current
            response - "impact" - "otherProfiles"
        } else if (credentials != null) {
            response - "issued"
        } else {
            response
        }
        check(JsonObject(summary - "effect" - "reviewId") == buildJsonObject {
            fields.forEach { (key, value) -> put(key, value) }
            put("role", checkNotNull(person.role))
            put("agentId", checkNotNull(person.agents).single())
        })
        issued = credentials
        reviewId = id
        reviewedOn = link
    }

    suspend fun apply(link: AssistantOperatorSession): Boolean {
        val id = checkNotNull(reviewId)
        reviewId = null
        check(approve.await() && reviewedOn === link && MANAGEMENT_SUSPENSION in link.methods)
        val result = link.request(MANAGEMENT_SUSPENSION, buildJsonObject {
            put("operation", "apply")
            put("reviewId", id)
        }) as JsonObject
        check(result.keys == setOf("reviewId", "outcome") && result.identifier("reviewId") == id)
        return when (result.identifier("outcome")) {
            "saved" -> true
            "check" -> false
            else -> error("Unknown access result")
        }
    }
}

// Only report the current profile state. A directory read cannot attribute it to a particular write.
internal class ProfileSuspensionCheck(
    session: AssistantOperatorSession,
    person: ManagementDirectory.Person,
) : ManagementCheck(session, MANAGEMENT_DIRECTORY, R.string.profile_access_recheck, R.string.profile_access_unavailable) {
    private val profile = person.id
    private val role = person.role
    private val agent = person.agents?.singleOrNull()
    private val updatedAt = person.updatedAt

    override suspend fun compare(session: AssistantOperatorSession): Int {
        val current = readManagementDirectory(session).people.singleOrNull { it.id == profile }
        return when {
            current == null || !current.canReviewSuspension() || current.updatedAt != updatedAt ||
                current.role != role || current.agents?.singleOrNull() != agent -> R.string.screen_member_changed
            current.archived -> R.string.profile_archived
            current.suspended -> R.string.profile_suspended
            else -> R.string.profile_not_suspended
        }
    }
}

@Composable
internal fun ProfileSuspensionFields(review: ProfileSuspension) {
    val person = review.person
    Text(person.name ?: stringResource(R.string.directory_unnamed))
    ManagementField(R.string.screen_management_profile, person.id)
    ManagementField(R.string.directory_direct, checkNotNull(person.role))
    ManagementField(R.string.profile_suspension_agent, checkNotNull(person.agents).single())
    val action = when {
        review.changeArchive -> {
            ProfileImpactFields(checkNotNull(review.impact))
            ManagementField(R.string.profile_shared_agent, checkNotNull(review.otherProfiles).toString())
            Text(stringResource(if (person.archived) R.string.profile_unarchive_hint else R.string.profile_archive_hint))
            if (person.archived) R.string.profile_unarchive else R.string.profile_archive
        }
        person.suspended -> {
            ManagementField(R.string.profile_resume_issued, checkNotNull(review.issued).toString())
            Text(stringResource(R.string.profile_resume_hint))
            R.string.profile_resume
        }
        else -> {
            Text(stringResource(R.string.profile_suspend_hint))
            R.string.profile_suspend
        }
    }
    Text(stringResource(R.string.profile_suspension_scope))
    Button(onClick = { review.approve.complete(true) }) {
        Text(stringResource(action))
    }
    TextButton(onClick = { review.approve.complete(false) }) { Text(stringResource(R.string.screen_assistant_back)) }
}

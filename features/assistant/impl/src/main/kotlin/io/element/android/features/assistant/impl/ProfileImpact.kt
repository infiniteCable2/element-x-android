/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.compound.theme.ElementTheme
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal const val MANAGEMENT_IMPACT = "users.management.impact"

internal data class ProfileImpact(
    val person: ManagementDirectory.Person,
    val channels: Int,
    val reservations: Int,
    val deviceLinks: Int,
    val issued: Int,
    val connections: Int?,
    val enrollment: Enrollment,
    val jobs: Jobs?,
    val configuration: Configuration?,
    val personalChannels: List<Channel>? = null,
) {
    data class Channel(val channel: String, val account: String, val sender: String)
    data class Enrollment(val invitations: Int, val applications: Int, val approvals: Int, val sponsored: Int)
    data class Configuration(
        val inventories: Int,
        val sites: Int,
        val managedSites: Int,
        val devices: Int,
        val offers: Int,
        val privateReaders: Int,
        val diagnosticViewers: Int,
        val setup: Int,
        val providerBindings: Int,
    )

    data class Jobs(val owned: Int, val enabled: Int, val incoming: Int, val unassigned: Int)
}

internal fun JsonObject.count(key: String): Int {
    val value = getValue(key) as JsonPrimitive
    check(!value.isString)
    return checkNotNull(value.intOrNull).also { check(it >= 0) }
}

internal suspend fun readProfileImpact(link: AssistantOperatorSession, person: ManagementDirectory.Person): ProfileImpact {
    check(MANAGEMENT_IMPACT in link.methods)
    return parseProfileImpact(link.request(MANAGEMENT_IMPACT, person.impactSubject()) as JsonObject, person)
}

// Reserved routes outlive phone credentials. Request identifiers only on explicit review.
internal suspend fun ProfileImpact.withPersonalChannels(link: AssistantOperatorSession): ProfileImpact {
    check(MANAGEMENT_IMPACT in link.methods && reservations > 0)
    val subject = person.impactSubject()
    val routes = linkedSetOf<ProfileImpact.Channel>()
    val seen = mutableSetOf<String>()
    var unresolved: Int? = null
    var after: String? = null
    do {
        val request = buildJsonObject {
            subject.forEach { (key, value) -> put(key, value) }
            put("view", "personalChannels")
            after?.let { put("after", it) }
        }
        val page = link.request(MANAGEMENT_IMPACT, request) as JsonObject
        check(page.keys - "next" == subject.keys + setOf("entries", "unresolved") && subject.all { (key, value) -> page[key] == value })
        val remaining = page.count("unresolved")
        check(remaining <= reservations && (unresolved == null || unresolved == remaining))
        unresolved = remaining
        val entries = page.getValue("entries") as JsonArray
        check(entries.size <= 2 && (entries.isNotEmpty() || after == null))
        for (entry in entries) {
            val row = entry as JsonObject
            check(row.keys == setOf("channelId", "accountId", "senderId"))
            fun field(key: String): String {
                val value = row.getValue(key) as JsonPrimitive
                check(value.isString && value.content.length in 1..512)
                check(value.content.none { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT })
                return value.content
            }
            val route = ProfileImpact.Channel(field("channelId"), field("accountId"), field("senderId"))
            check(route.channel != "gateway" && routes.add(route))
        }
        val expected = reservations - remaining
        check(routes.size <= minOf(channels, expected))
        after = if ("next" in page) page.identifier("next").also {
            check(entries.size == 2 && routes.size < expected && ENROLLMENT_REVIEW_ID.matches(it) && seen.add(it) && seen.size < 256)
        } else null
        check(after != null || routes.size == expected)
    } while (after != null)
    return copy(personalChannels = routes.toList())
}

internal fun ManagementDirectory.Person.impactSubject() = buildJsonObject {
    put("profileId", id)
    put("updatedAt", updatedAt)
}

internal fun parseProfileImpact(row: JsonObject, person: ManagementDirectory.Person): ProfileImpact {
    val params = person.impactSubject()
    check(row.keys == params.keys + setOf("channels", "reservations", "deviceLinks", "issued", "connections", "enrollment", "jobs", "configuration"))
    check(params.all { (key, value) -> row[key] == value })
    val enrollment = (row.getValue("enrollment") as JsonObject).run {
        check(keys == setOf("invitations", "applications", "approvals", "sponsored"))
        ProfileImpact.Enrollment(count("invitations"), count("applications"), count("approvals"), count("sponsored"))
    }
    val jobs = row.getValue("jobs").takeUnless { it == JsonNull }?.let { it as JsonObject }?.run {
        check(keys == setOf("owned", "enabled", "incoming", "unassigned"))
        ProfileImpact.Jobs(count("owned"), count("enabled"), count("incoming"), count("unassigned")).also {
            check(it.enabled <= it.owned)
        }
    }
    val configuration = row.getValue("configuration").takeUnless { it == JsonNull }?.let { it as JsonObject }?.run {
        check(keys == setOf("inventories", "sites", "managedSites", "devices", "offers", "privateReaders", "diagnosticViewers", "setup", "providerBindings"))
        ProfileImpact.Configuration(
            count("inventories"), count("sites"), count("managedSites"), count("devices"),
            count("offers"), count("privateReaders"), count("diagnosticViewers"), count("setup"), count("providerBindings"),
        ).also {
            check(it.inventories <= 1)
            check(it.inventories == 1 || (it.sites == 0 && it.managedSites == 0 && it.devices == 0 && it.offers == 0))
        }
    }
    val devices = row.count("deviceLinks")
    val issued = row.count("issued")
    check(issued <= devices)
    return ProfileImpact(
        person,
        row.count("channels"),
        row.count("reservations"),
        devices,
        issued,
        if (row.getValue("connections") == JsonNull) null else row.count("connections"),
        enrollment,
        jobs,
        configuration,
    )
}

@Composable
internal fun ProfileImpactFields(impact: ProfileImpact) {
    Text(stringResource(R.string.profile_impact_access), style = ElementTheme.typography.fontBodyMdMedium)
    if (impact.person.suspended && impact.issued > 0) {
        Text(stringResource(R.string.profile_suspended_credentials), style = ElementTheme.typography.fontBodyMdMedium)
    }
    ManagementField(R.string.profile_impact_channels, impact.channels.toString())
    ManagementField(R.string.profile_impact_reserved, impact.reservations.toString())
    impact.personalChannels?.let { routes ->
        Text(stringResource(R.string.profile_channels_hint))
        for (route in routes) {
            ManagementField(R.string.profile_channel_sender, route.sender)
            ManagementField(R.string.profile_channel_service, route.channel)
            ManagementField(R.string.screen_management_gateway, route.account)
        }
        if (impact.reservations > routes.size) {
            ManagementField(R.string.profile_channels_unresolved, (impact.reservations - routes.size).toString())
        }
    }
    ManagementField(R.string.profile_impact_devices, impact.deviceLinks.toString())
    ManagementField(R.string.profile_impact_issued, impact.issued.toString())
    ManagementField(R.string.profile_impact_connections, impact.connections?.toString() ?: stringResource(R.string.profile_impact_unknown))
    Text(stringResource(R.string.profile_impact_enrollment), style = ElementTheme.typography.fontBodyMdMedium)
    ManagementField(R.string.profile_impact_invited, impact.enrollment.invitations.toString())
    ManagementField(R.string.profile_impact_waiting, impact.enrollment.applications.toString())
    ManagementField(R.string.profile_impact_approved, impact.enrollment.approvals.toString())
    ManagementField(R.string.profile_impact_sponsored, impact.enrollment.sponsored.toString())
    Text(stringResource(R.string.profile_impact_scheduled), style = ElementTheme.typography.fontBodyMdMedium)
    val jobs = impact.jobs
    if (jobs == null) {
        Text(stringResource(R.string.profile_impact_unknown))
    } else {
        ManagementField(R.string.profile_impact_owned, jobs.owned.toString())
        ManagementField(R.string.profile_impact_enabled, jobs.enabled.toString())
        ManagementField(R.string.profile_impact_incoming, jobs.incoming.toString())
        ManagementField(R.string.profile_impact_unassigned, jobs.unassigned.toString())
    }
    Text(stringResource(R.string.profile_config_heading), style = ElementTheme.typography.fontBodyMdMedium)
    val config = impact.configuration
    if (config == null) {
        Text(stringResource(R.string.profile_impact_unknown))
    } else {
        ManagementField(R.string.profile_config_inventories, config.inventories.toString())
        ManagementField(R.string.profile_config_sites, config.sites.toString())
        ManagementField(R.string.profile_config_delegated, config.managedSites.toString())
        ManagementField(R.string.profile_config_devices, config.devices.toString())
        ManagementField(R.string.profile_config_offers, config.offers.toString())
        ManagementField(R.string.profile_config_readers, config.privateReaders.toString())
        ManagementField(R.string.profile_config_diagnostics, config.diagnosticViewers.toString())
        ManagementField(R.string.profile_config_setup, config.setup.toString())
        ManagementField(R.string.profile_config_providers, config.providerBindings.toString())
        Text(stringResource(R.string.profile_config_note))
    }
    Text(stringResource(R.string.profile_impact_hint))
}

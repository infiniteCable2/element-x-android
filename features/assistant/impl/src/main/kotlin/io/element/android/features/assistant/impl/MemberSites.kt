/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val MANAGEMENT_SITES = "users.management.sites"

internal enum class SiteAction(val wire: String, val label: Int, val hint: Int, val result: Int) {
    Create("create", R.string.site_start, R.string.site_start_hint, R.string.site_started),
    Show("show", R.string.site_show, R.string.site_show_hint, R.string.site_shown),
    Hide("hide", R.string.site_hide, R.string.site_hide_hint, R.string.site_hidden),
    Grant("grant", R.string.site_grant, R.string.site_hint, R.string.site_added),
    Revoke("revoke", R.string.site_revoke, R.string.site_revoke_hint, R.string.site_removed),
}

internal data class SiteChoice(val action: SiteAction, val choiceId: String)
internal data class ReviewedSite(val id: String, val name: String, val visible: Boolean, val delegated: Boolean, val actions: List<SiteChoice>)

internal class SiteSelection(
    val person: MemberRole,
    val sites: List<ReviewedSite>,
    val create: SiteChoice?,
    val hasInventory: Boolean? = null,
) {
    val select = CompletableDeferred<SiteChoice?>()

    fun target(choice: SiteChoice) = sites.singleOrNull { site -> site.actions.any { it === choice } }
}

internal class SiteReadback(form: SiteSelection, selected: SiteChoice, session: AssistantOperatorSession) :
    MemberReadback(form.person, session, MANAGEMENT_SITES, R.string.site_recheck, R.string.site_unavailable) {
    private val action = selected.action
    private val siteId = if (form.create === selected) null else checkNotNull(form.target(selected)).id

    override suspend fun read(session: AssistantOperatorSession): Int {
        val person = resolve(session) ?: return R.string.screen_member_changed
        val current = MemberSites(session).load(person)
        if (action == SiteAction.Create) {
            return when (current.hasInventory) {
                true -> R.string.site_inventory_present
                false -> R.string.site_changed
                null -> R.string.site_inconclusive
            }
        }
        if (current.hasInventory != true) return R.string.site_inconclusive
        val site = current.sites.singleOrNull { it.id == siteId } ?: return R.string.site_inconclusive
        val expectedVisible = action != SiteAction.Hide
        val expectedDelegation = action == SiteAction.Grant
        return when {
            site.visible != expectedVisible || site.delegated != expectedDelegation -> R.string.site_changed
            !site.visible -> R.string.site_now_hidden
            site.delegated -> R.string.site_now_delegated
            else -> R.string.site_now_visible
        }
    }
}

internal class MemberSites(private val session: AssistantOperatorSession) {
    private var review: SiteSelection? = null

    suspend fun load(person: MemberRole): SiteSelection {
        review = null
        check(MANAGEMENT_SITES in session.methods)
        val member = checkNotNull(person.existing)
        val rows = mutableListOf<ReviewedSite>()
        val cursors = mutableSetOf<String>()
        val sites = mutableSetOf<String>()
        val tokens = mutableSetOf<String>()
        var create: SiteChoice? = null
        var hasInventory: Boolean? = null
        var cursor: String? = null
        fun issue(action: SiteAction, token: String): SiteChoice {
            check(tokens.add(token))
            check(action == SiteAction.Hide || action == SiteAction.Revoke || MatrixOperatorConnection.PERSONAL_PAIRING in person.scopes)
            return SiteChoice(action, token)
        }
        do {
            val page = session.request(MANAGEMENT_SITES, buildJsonObject {
                put("operation", "list")
                put("reviewId", member.reviewId)
                cursor?.let { put("after", it) }
            }) as JsonObject
            val present = if ("hasInventory" in page) page.inventoryFlag("hasInventory") else null
            if (cursor == null) hasInventory = present else check(hasInventory == present)
            if ("createId" in page) {
                check(hasInventory != true)
                check(cursor == null)
                create = issue(SiteAction.Create, page.inventoryText("createId"))
            }
            cursor = if ("next" in page) page.inventoryText("next").also { check(cursors.add(it)) } else null
            val entries = page.getValue("entries") as JsonArray
            check(entries.size <= 8 && rows.size + entries.size <= 64 && (cursor == null || entries.isNotEmpty()))
            for (row in entries) {
                check(row is JsonObject)
                val id = row.inventoryText("id")
                val visible = row.inventoryFlag("visible")
                val delegated = row.inventoryFlag("delegated")
                check(sites.add(id) && ((create == null && hasInventory != false) || !visible && !delegated))
                val options = row.getValue("actions") as JsonObject
                val actions = options.keys.map { key ->
                    val action = SiteAction.entries.single { it.wire == key }
                    check(when (action) {
                        SiteAction.Create -> false
                        SiteAction.Show -> !visible && !delegated
                        SiteAction.Hide, SiteAction.Grant -> visible && !delegated
                        SiteAction.Revoke -> delegated
                    })
                    issue(action, options.inventoryText(key))
                }
                rows.add(ReviewedSite(id, row.inventoryText("name", 48), visible, delegated, actions))
            }
        } while (cursor != null)
        return SiteSelection(person, rows.toList(), create, hasInventory).also { review = it }
    }

    suspend fun apply(selected: SiteChoice) {
        val form = checkNotNull(review)
        check(form.create === selected || form.target(selected) != null)
        review = null
        val id = checkNotNull(form.person.existing).reviewId
        val receipt = session.request(MANAGEMENT_SITES, buildJsonObject {
            put("operation", "apply")
            put("reviewId", id)
            put("choiceId", selected.choiceId)
        })
        check(receipt == buildJsonObject {
            put("reviewId", id)
            put("choiceId", selected.choiceId)
            put("action", selected.action.wire)
        })
    }
}

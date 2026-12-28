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

internal const val MANAGEMENT_OFFERS = "users.management.offers"

internal data class OfferChoice(val device: DeviceOffer, val offerId: String, val offered: Boolean)

internal class OfferSelection(val person: MemberRole, val choices: List<OfferChoice>) {
    val canOffer = MatrixOperatorConnection.PERSONAL_PAIRING in person.scopes

    init {
        check(canOffer || choices.all { it.offered })
    }

    val select = CompletableDeferred<OfferChoice?>()
}

internal class OfferReadback(form: OfferSelection, selected: OfferChoice, session: AssistantOperatorSession) :
    MemberReadback(form.person, session, MANAGEMENT_OFFERS, R.string.offer_recheck, R.string.offer_unavailable) {
    private val device = selected.device
    private val expected = !selected.offered

    init {
        check(form.choices.any { it === selected })
    }

    override suspend fun read(session: AssistantOperatorSession): Int {
        val person = resolve(session) ?: return R.string.screen_member_changed
        // Accepted devices also disappear from this list. Absence cannot prove withdrawal.
        val current = MemberOffers(session).load(person).choices.singleOrNull { it.device == device }
            ?: return R.string.offer_inconclusive
        return when {
            current.offered != expected -> R.string.offer_changed
            expected -> R.string.offer_present
            else -> R.string.offer_absent
        }
    }
}

internal class MemberOffers(private val session: AssistantOperatorSession) {
    private var review: OfferSelection? = null

    suspend fun load(person: MemberRole): OfferSelection {
        review = null
        check(MANAGEMENT_OFFERS in session.methods)
        val member = checkNotNull(person.existing)
        val choices = mutableListOf<OfferChoice>()
        val cursors = mutableSetOf<String>()
        val devices = mutableSetOf<String>()
        val tokens = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = session.request(MANAGEMENT_OFFERS, buildJsonObject {
                put("operation", "list")
                put("reviewId", member.reviewId)
                cursor?.let { put("after", it) }
            }) as JsonObject
            cursor = if ("next" in page) page.inventoryText("next").also { check(cursors.add(it)) } else null
            val rows = page.getValue("entries") as JsonArray
            check(rows.size <= 4 && choices.size + rows.size <= 128 && (cursor == null || rows.isNotEmpty()))
            for (row in rows) {
                check(row is JsonObject)
                val grants = checkNotNull(row.agentGrants())
                check(AgentGrant.Read in grants)
                val device = DeviceOffer(
                    id = row.inventoryText("id"),
                    name = row.inventoryText("name", 80),
                    kind = row.inventoryText("kind"),
                    provider = row.inventoryText("provider"),
                    agentGrants = grants,
                )
                val offerId = row.inventoryText("offerId")
                check(devices.add(device.id) && tokens.add(offerId))
                choices.add(OfferChoice(device, offerId, row.inventoryFlag("offered")))
            }
        } while (cursor != null)
        return OfferSelection(person, choices.toList()).also { review = it }
    }

    suspend fun apply(selected: OfferChoice) {
        val form = checkNotNull(review)
        check(MANAGEMENT_OFFERS in session.methods && form.choices.any { it === selected })
        review = null
        val id = checkNotNull(form.person.existing).reviewId
        val receipt = session.request(MANAGEMENT_OFFERS, buildJsonObject {
            put("operation", "apply")
            put("reviewId", id)
            put("offerId", selected.offerId)
        })
        check(receipt == buildJsonObject {
            put("reviewId", id)
            put("offerId", selected.offerId)
            put("offered", !selected.offered)
        })
    }
}

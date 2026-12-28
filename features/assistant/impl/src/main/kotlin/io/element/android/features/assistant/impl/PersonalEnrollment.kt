/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

internal fun isPersonalAgentId(id: String): Boolean = id.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}"))

internal data class PersonalOffer(val invitation: String, val scopes: List<String>, val expiresAt: Long) {
    companion object {
        fun read(challenge: JsonObject, invitation: String, operation: String): PersonalOffer {
            val offer = challenge.getValue("enrollment") as JsonObject
            check(offer.keys == setOf("id", "operation", "scopes", "expiresAtMs"))
            check(offer.getValue("id") == JsonPrimitive(invitation))
            check(offer.getValue("operation") == JsonPrimitive(operation))
            val issuedAt = challenge.number("ts")
            val expires = offer.number("expiresAtMs")
            check(issuedAt > 0 && expires - issuedAt in 1L..600_000L)
            return PersonalOffer(invitation, offer.personalScopes("scopes"), expires)
        }
    }
}

internal enum class EnrollmentOutcome { Pending, Approved, Rejected, Withdrawn }

internal data class PersonalReceipt(
    val requestId: String,
    val outcome: EnrollmentOutcome,
    val granted: List<String>,
    val fingerprint: String,
    val agentId: String? = null,
    val operatorSetup: Boolean = false,
) {
    val ended: Boolean get() = outcome == EnrollmentOutcome.Rejected || outcome == EnrollmentOutcome.Withdrawn

    // A refresh may end an approval, but cannot silently replace the reviewed grant.
    fun checkedAfter(previous: PersonalReceipt?): PersonalReceipt {
        if (previous != null) {
            check(requestId == previous.requestId && fingerprint == previous.fingerprint)
            check(previous.outcome == EnrollmentOutcome.Pending || this == previous || (previous.outcome == EnrollmentOutcome.Approved && ended))
        }
        return this
    }

    companion object {
        fun read(receipt: JsonObject, offer: PersonalOffer, status: Boolean, fingerprint: String): PersonalReceipt {
            val request = receipt.getValue("requestId") as JsonPrimitive
            require(request.isString && request.content.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
            check(receipt.number("expiresAtMs") == offer.expiresAt)
            val outcome = if (status) {
                EnrollmentOutcome.entries.single { receipt["status"] == JsonPrimitive(it.name.lowercase()) }
            } else {
                EnrollmentOutcome.Pending
            }
            val approved = outcome == EnrollmentOutcome.Approved
            val fields = buildSet {
                add("requestId")
                add("expiresAtMs")
                if (status) add("status")
                if (approved) {
                    add("approvedScopes")
                    if ("agentId" in receipt) add("agentId")
                    if ("operatorSetup" in receipt) add("operatorSetup")
                }
            }
            check(receipt.keys == fields)
            val granted = if (approved) receipt.personalScopes("approvedScopes") else emptyList()
            require(offer.scopes.containsAll(granted))
            val agentId = receipt["agentId"]?.let {
                val value = it as JsonPrimitive
                require(value.isString && isPersonalAgentId(value.content))
                value.content
            }
            val operatorSetup = "operatorSetup" in receipt
            if (operatorSetup) {
                require(receipt["operatorSetup"] == JsonPrimitive(true) && agentId == null)
                require(granted == MatrixOperatorConnection.INITIAL_SCOPES && offer.scopes == granted)
            }
            return PersonalReceipt(request.content, outcome, granted, fingerprint, agentId, operatorSetup)
        }
    }
}

private fun JsonObject.number(field: String) = (getValue(field) as JsonPrimitive).also { require(!it.isString) }
    .longOrNull?.also { require(it > 0) } ?: error("Invalid enrollment time")

internal fun JsonObject.personalScopes(field: String): List<String> {
    val names = (getValue(field) as JsonArray).map { (it as JsonPrimitive).also { value -> check(value.isString) }.content }
    require("operator.read" in names && names.distinct() == names && MatrixOperatorConnection.PERSONAL_SCOPES.containsAll(names))
    return names.sorted()
}

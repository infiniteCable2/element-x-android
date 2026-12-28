/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.assistant.impl

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonObject
import java.util.Base64

enum class MatrixApproval { Device, Independent }

fun decodeMatrixApproval(body: String, user: String, device: String): MatrixApproval {
    val policy = Json.parseToJsonElement(body).jsonObject
    require(policy.keys == setOf("user", "device", "approval_mode"))
    require(policy["user"] == JsonPrimitive(user) && policy["device"] == JsonPrimitive(device))
    return MatrixApproval.entries.single { policy["approval_mode"] == JsonPrimitive(it.name.lowercase()) }
}

/** Matches the server's signed_input. The random reference binds the exact session and server deadline. */
internal class MatrixOperation private constructor(
    val user: String,
    val device: String,
    val reference: String,
    val operation: String,
    val subject: String,
    val targetDevice: String?,
    val grant: String?,
    val expires: Long,
) {
    fun input(now: Long): ByteArray {
        require(now < expires)
        return buildJsonArray {
            listOf("matrix-accounts", user, device, reference, operation, subject, targetDevice, grant)
                .forEach { add(JsonPrimitive(it)) }
        }.toString().encodeToByteArray()
    }

    companion object {
        fun read(entry: GrantEntry): MatrixOperation {
            require(entry.state == GrantState.Pending && entry.confirmation == null)
            return MatrixOperation(entry.user, entry.device, entry.ref, "accounts_read", entry.user, null, null, entry.expires)
        }

        fun change(box: EnrolInbox, row: EnrolRow): MatrixOperation {
            require(box.approval == MatrixApproval.Device && !box.reviewer && row in box.rows)
            require(row.state == EnrolState.Pending && box.creator == box.account && box.device == box.loginDevice)
            require(row.user != box.account && (row.purpose == EnrolPurpose.Logout) == (row.targetDevice != null))
            return MatrixOperation(
                box.account, box.device, row.ref, row.purpose.wire.removeSuffix("_local"),
                row.user, row.targetDevice, box.grant, minOf(box.expires, row.expires),
            )
        }
    }
}

internal fun signatureValue(bytes: ByteArray): String {
    require(bytes.size in 8..72)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 */
package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class MatrixApprovalTest {
    private val user = "@helper:example.org"
    private val subject = "@family:example.org"
    private val ref = "a".repeat(32)
    private val grant = "b".repeat(32)

    @Test
    fun modeComesFromTheAuthenticatedAccountAndDevice() {
        val body = """{"user":"$user","device":"PHONE","approval_mode":"device"}"""
        assertThat(decodeMatrixApproval(body, user, "PHONE")).isEqualTo(MatrixApproval.Device)
        val review = body.replace("\"device\"}", "\"independent\"}")
        assertThat(decodeMatrixApproval(review, user, "PHONE")).isEqualTo(MatrixApproval.Independent)
        for (invalid in listOf(
            body.replace(user, subject),
            body.replace("PHONE", "TABLET"),
            body.replace("\"device\"}", "\"unknown\"}"),
            body.dropLast(1) + ""","admin":true}""",
            "{}",
        )) {
            assertThat(runCatching { decodeMatrixApproval(invalid, user, "PHONE") }.isFailure).isTrue()
        }
    }

    @Test
    fun readProofMatchesTheServerContractAndIsBoundToOneReference() {
        val entry = GrantEntry(ref, user, "PHONE", GrantState.Pending, 3000)
        val operation = MatrixOperation.read(entry)
        val expected = """["matrix-accounts","$user","PHONE","$ref","accounts_read","$user",null,null]"""
        assertThat(operation.input(1).decodeToString()).isEqualTo(expected)
        assertThat(runCatching { operation.input(3000) }.isFailure).isTrue()
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        assertThat(encodePoint(key.public as ECPublicKey)).matches("04[0-9a-f]{128}")
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(key.private)
        signer.update(operation.input(2))
        val proof = signatureValue(signer.sign())
        val command = GrantCommand(GrantAction.Confirm, entry, proof)
        val body = Json.parseToJsonElement(command.body(3)).jsonObject
        assertThat(body.keys).containsExactly("action", "ref", "signature")
        assertThat(body.getValue("action").jsonPrimitive.content).isEqualTo("confirm")
        val bytes = Base64.getUrlDecoder().decode(body.getValue("signature").jsonPrimitive.content)
        signer.initVerify(key.public)
        signer.update(expected.encodeToByteArray())
        assertThat(signer.verify(bytes)).isTrue()
        signer.update(expected.replace(ref, grant).encodeToByteArray())
        assertThat(signer.verify(bytes)).isFalse()
        assertThat(runCatching { command.body(3000) }.isFailure).isTrue()
        assertThat(runCatching { GrantCommand(GrantAction.Confirm, entry).body(1) }.isFailure).isTrue()
    }

    @Test
    fun everyChangeUsesItsOwnTargetGrantAndOperation() {
        for (purpose in EnrolPurpose.entries) {
            val device = if (purpose == EnrolPurpose.Logout) "LOST" else null
            val row = EnrolRow(ref, subject, EnrolState.Pending, 500, purpose = purpose, targetDevice = device)
            val box = EnrolInbox(
                user, "PHONE", false, user, "PHONE", grant, 800, listOf(row),
                recoveryUsers = listOf(subject), lockActions = mapOf(subject to purpose),
                logoutDevices = mapOf(subject to mapOf("LOST" to grant)), approval = MatrixApproval.Device,
            )
            val op = MatrixOperation.change(box, row)
            val action = if (purpose.requiresApply) EnrolAction.Apply else EnrolAction.Issue
            val expected = """["matrix-accounts","$user","PHONE","$ref","${purpose.name.lowercase()}","$subject",${if (device == null) "null" else "\"LOST\""},"$grant"]"""
            assertThat(op.input(1).decodeToString()).isEqualTo(expected)
            assertThat(runCatching { EnrolCommand(box, action, row).body(10) }.isFailure).isTrue()
            val command = EnrolCommand(box, action, row, signature = "synthetic-proof")
            val body = Json.parseToJsonElement(command.body(10)).jsonObject
            assertThat(body.getValue("signature").jsonPrimitive.content).isEqualTo("synthetic-proof")
            assertThat(body.getValue("action").jsonPrimitive.content).isEqualTo(purpose.execution)
            assertThat(runCatching { command.body(500) }.isFailure).isTrue()
            val independent = EnrolInbox(user, "PHONE", false, user, "PHONE", grant, 800, listOf(row))
            assertThat(runCatching { EnrolCommand(independent, action, row, signature = "proof").body(1) }.isFailure).isTrue()
        }
    }
}

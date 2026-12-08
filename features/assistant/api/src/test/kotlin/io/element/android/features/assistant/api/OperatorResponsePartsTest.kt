/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.api

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.util.Base64

class OperatorResponsePartsTest {
    private val wire = """{"type":"res","id":"r","payload":"Büro"}""".toByteArray()
    private fun part(index: Int, count: Int, bytes: ByteArray, id: String = "r") = buildJsonObject {
        put("id", id)
        put("index", index)
        put("count", count)
        put("data", Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
    }

    @Test
    fun `UTF8 split inside a character is decoded only after complete assembly`() {
        val split = wire.indexOf(0xc3.toByte()) + 1
        val parts = OperatorResponseParts("r")
        assertThat(parts.append(part(0, 2, wire.copyOfRange(0, split)))).isNull()
        assertThat(parts.append(part(1, 2, wire.copyOfRange(split, wire.size)))).isEqualTo(Json.parseToJsonElement(wire.decodeToString()))
    }

    @Test
    fun `malformed bounds, encoding, correlation and ordering are rejected`() {
        val invalid = listOf(
            part(0, 44, wire),
            part(1, 2, wire),
            part(0, 1, wire, "another"),
            part(0, 1, ByteArray(6145)),
            part(0, 1, """{"type":"res","id":"another"}""".toByteArray()),
            part(0, 1, byteArrayOf(0xc3.toByte())),
        )
        invalid.forEach { assertThat(runCatching { OperatorResponseParts("r").append(it) }.isFailure).isTrue() }
        val chunks = OperatorResponseParts("r")
        chunks.append(part(0, 2, wire))
        assertThat(runCatching { chunks.append(part(0, 2, wire)) }.isFailure).isTrue()
        assertThat(runCatching { chunks.append(part(1, 3, wire)) }.isFailure).isTrue()
    }

    @Test
    fun `aggregate larger than 256 KiB is rejected before decoding`() {
        val chunks = OperatorResponseParts("r")
        repeat(42) { chunks.append(part(it, 43, ByteArray(6144))) }
        assertThat(runCatching { chunks.append(part(42, 43, ByteArray(6144))) }.isFailure).isTrue()
    }
}

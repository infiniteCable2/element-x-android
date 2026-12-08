/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64

/** Bound to one in-flight request on one authenticated link. Parts are independently base64url encoded. */
class OperatorResponseParts(private val requestId: String) {
    private val bytes = ByteArrayOutputStream()
    private var expectedCount = 0
    private var nextIndex = 0
    val started get() = nextIndex > 0

    fun append(payload: JsonObject): JsonObject? {
        require(payload.string("id") == requestId)
        val count = integer(payload, "count")
        val index = integer(payload, "index")
        require(count in 1..43 && index == nextIndex && index < count && (index == 0 || count == expectedCount))
        val data = requireNotNull(payload.string("data"))
        require(data.length in 1..8192 && data.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' })
        val part = Base64.getUrlDecoder().decode(data)
        require(part.size in 1..6144 && bytes.size() + part.size <= 256 * 1024)
        bytes.write(part)
        expectedCount = count
        nextIndex++
        if (nextIndex < count) return null
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        return (Json.parseToJsonElement(text) as JsonObject).also {
            require(it.string("type") == "res" && it.string("id") == requestId)
        }
    }

    private fun integer(payload: JsonObject, key: String) =
        requireNotNull((payload[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull)
}

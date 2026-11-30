/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.api.timeline.item.event

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object AssistantCallEvent {
    const val NAMESPACE = "io.openclaw.conversation"
    const val VERSION = 1
    const val PURPOSE = "assistant-voice"

    fun isNotificationType(type: String): Boolean = when (type) {
        "m.rtc.notification", "org.matrix.msc4075.rtc.notification", "org.matrix.msc4075.call.notify" -> true
        else -> false
    }

    fun requestId(content: JsonObject): String? {
        val marker = content[NAMESPACE] as? JsonObject ?: return null
        if (marker["version"] != JsonPrimitive(VERSION) || marker["purpose"] != JsonPrimitive(PURPOSE)) return null
        return (marker["request_id"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Reserve room in the 12 KiB UTF-8 carrier for the reply and envelope metadata. */
internal fun List<JsonObject>.withinToolboxResultBudget(): JsonArray {
    var available = 7 * 1024 - 2 // Array brackets.
    val items = takeWhile { item ->
        available -= item.toString().toByteArray(Charsets.UTF_8).size + 1 // Allow for a comma.
        available >= 0
    }
    return JsonArray(items)
}

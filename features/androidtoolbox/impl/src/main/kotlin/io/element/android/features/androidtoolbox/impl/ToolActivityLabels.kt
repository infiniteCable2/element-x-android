/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.content.Context
import android.content.res.Configuration
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.element.android.libraries.di.annotations.ApplicationContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Resolve both languages once per resource, independently of the phone's current locale. */
@SingleIn(AppScope::class)
class ToolActivityLabels @Inject constructor(@ApplicationContext context: Context) {
    private val english = context.resourcesFor(Locale.ENGLISH)
    private val german = context.resourcesFor(Locale.GERMAN)
    private val cache = ConcurrentHashMap<Int, JsonObject>()

    fun resolve(label: Int): JsonObject = cache.computeIfAbsent(label) {
        buildJsonObject {
            put("actions", buildJsonObject {
                put("en", english.getString(label))
                put("de", german.getString(label))
            })
        }
    }

    private fun Context.resourcesFor(locale: Locale) = createConfigurationContext(
        Configuration().apply { setLocale(locale) }
    ).resources
}

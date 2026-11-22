/* SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial. */

package io.element.android.libraries.preferences.api.store

/** Display metadata for an approved access point. */
enum class AssistantWifiBand(val storageValue: String) {
    GHZ_2_4("2.4"),
    GHZ_5("5"),
    GHZ_6("6"),
    GHZ_60("60"),
}

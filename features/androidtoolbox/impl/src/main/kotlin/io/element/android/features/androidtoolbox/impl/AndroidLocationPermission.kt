/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager

enum class AndroidLocationPermission {
    None,
    Approximate,
    Precise;

    companion object {
        fun read(context: Context): AndroidLocationPermission = when {
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED -> Precise
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED -> Approximate
            else -> None
        }
    }
}

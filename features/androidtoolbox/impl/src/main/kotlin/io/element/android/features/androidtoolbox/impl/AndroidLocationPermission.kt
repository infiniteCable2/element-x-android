/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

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

        fun readBackground(context: Context): AndroidLocationPermission =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
            ) {
                None
            } else {
                read(context)
            }
    }
}

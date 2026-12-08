import extension.testCommonDependencies

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

plugins {
    id("io.element.android-library")
}

android { namespace = "io.element.android.features.assistant.api" }

dependencies {
    api(projects.libraries.matrix.api)
    api(libs.serialization.json)
    implementation(libs.coroutines.core)
    testCommonDependencies(libs)
}

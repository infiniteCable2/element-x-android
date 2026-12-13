import extension.setupDependencyInjection
import extension.testCommonDependencies

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

plugins {
    id("io.element.android-library")
}

android {
    namespace = "io.element.android.features.androidtoolbox.impl"
    testOptions.unitTests.isIncludeAndroidResources = true
}
setupDependencyInjection()

dependencies {
    api(projects.features.androidtoolbox.api)
    implementation(projects.libraries.architecture)
    implementation(projects.libraries.di)
    implementation(projects.libraries.core)
    implementation(projects.libraries.cryptography.api)
    implementation(projects.libraries.matrix.api)
    implementation(projects.libraries.preferences.api)
    implementation(libs.androidx.core)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.google.tink)
    implementation(libs.coroutines.core)
    implementation("io.openclaw.devices:network-node-jvm:1.0.0")
    implementation(platform(libs.network.okhttp.bom))
    implementation(libs.network.okhttp.okhttp)
    testCommonDependencies(libs)
    testImplementation(projects.features.androidtoolbox.test)
    testImplementation(projects.libraries.cryptography.impl)
    testImplementation(projects.libraries.cryptography.test)
}

import extension.setupDependencyInjection
import extension.testCommonDependencies

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

plugins {
    id("io.element.android-compose-library")
}

android {
    namespace = "io.element.android.features.assistant.impl"
    testOptions.unitTests.isIncludeAndroidResources = true
}
setupDependencyInjection()

dependencies {
    api(projects.features.assistant.api)
    implementation(projects.features.androidtoolbox.api)
    implementation(projects.libraries.architecture)
    implementation(projects.libraries.core)
    implementation(projects.libraries.di)
    implementation(projects.libraries.designsystem)
    implementation(projects.libraries.preferences.api)
    implementation(projects.libraries.uiStrings)
    implementation(projects.libraries.qrcode)
    implementation(platform(libs.network.okhttp.bom))
    implementation(libs.network.okhttp.okhttp)
    implementation(libs.coroutines.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.biometric)
    implementation(projects.features.lockscreen.api)
    testCommonDependencies(libs, true)
}

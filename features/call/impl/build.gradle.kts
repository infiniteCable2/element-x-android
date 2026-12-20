import extension.buildConfigFieldStr
import extension.readLocalProperty
import extension.setupDependencyInjection
import extension.testCommonDependencies
import java.security.MessageDigest

/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2024 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

plugins {
    id("io.element.android-compose-library")
    id("kotlin-parcelize")
    alias(libs.plugins.kotlin.serialization)
}

val viewportWidgetAssets = providers.gradleProperty("elementCallViewportAssets").orNull

if (viewportWidgetAssets != null) {
    val expectedVersion = libs.element.call.embedded.get().version
    val marker = file(viewportWidgetAssets).resolve(".viewport-version")
    val patchMarker = marker.resolveSibling(".viewport-patch-sha256")
    val patch = rootProject.file("tools/element-call-viewport/element-call-v$expectedVersion.patch")
    val patchHash = MessageDigest.getInstance("SHA-256").digest(patch.readBytes()).joinToString("") { "%02x".format(it) }
    require(
        marker.isFile && marker.readText().trim() == expectedVersion &&
            patchMarker.isFile && patchMarker.readText().trim() == patchHash
    ) {
        "Rebuild Element Call $expectedVersion using tools/element-call-viewport/build.mjs before supplying elementCallViewportAssets"
    }
}

val prepareWidget = tasks.register<extension.CallWidgetAssetsTask>("prepareElementCallWidget") {
    recipe.set(rootProject.layout.projectDirectory.dir("tools/element-call-viewport"))
    assets.set(layout.buildDirectory.dir("generated/elementCallWidget"))
}
androidComponents.onVariants { variant ->
    if (viewportWidgetAssets == null) {
        variant.sources.assets?.addGeneratedSourceDirectory(prepareWidget, extension.CallWidgetAssetsTask::assets)
    } else {
        require(file(viewportWidgetAssets).resolve("element-call/index.html").isFile)
        variant.sources.assets?.addStaticSourceDirectory(viewportWidgetAssets)
    }
}

android {
    namespace = "io.element.android.features.call.impl"

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    defaultConfig {
        buildConfigFieldStr(
            name = "SENTRY_DSN",
            value = System.getenv("ELEMENT_CALL_SENTRY_DSN")
                ?: readLocalProperty("features.call.sentry.dsn")
                ?: ""
        )
        buildConfigFieldStr(
            name = "POSTHOG_USER_ID",
            value = System.getenv("ELEMENT_CALL_POSTHOG_USER_ID")
                ?: readLocalProperty("features.call.posthog.userid")
                ?: ""
        )
        buildConfigFieldStr(
            name = "POSTHOG_API_HOST",
            value = System.getenv("ELEMENT_CALL_POSTHOG_API_HOST")
                ?: readLocalProperty("features.call.posthog.api.host")
                ?: ""
        )
        buildConfigFieldStr(
            name = "POSTHOG_API_KEY",
            value = System.getenv("ELEMENT_CALL_POSTHOG_API_KEY")
                ?: readLocalProperty("features.call.posthog.api.key")
                ?: ""
        )
        buildConfigFieldStr(
            name = "RAGESHAKE_URL",
            value = System.getenv("ELEMENT_CALL_RAGESHAKE_URL")
                ?: readLocalProperty("features.call.regeshake.url")
                ?: ""
        )
    }
}

setupDependencyInjection(generateNodeFactories = false)

dependencies {
    implementation(projects.appconfig)
    implementation(projects.features.enterprise.api)
    implementation(projects.libraries.architecture)
    implementation(projects.libraries.androidutils)
    implementation(projects.libraries.audio.api)
    implementation(projects.libraries.core)
    implementation(projects.libraries.designsystem)
    implementation(projects.libraries.featureflag.api)
    implementation(projects.libraries.matrix.api)
    implementation(projects.libraries.matrixmedia.api)
    implementation(projects.libraries.network)
    implementation(projects.libraries.preferences.api)
    implementation(projects.libraries.push.api)
    implementation(projects.libraries.uiStrings)
    implementation(projects.services.analytics.api)
    implementation(projects.services.appnavstate.api)
    implementation(projects.services.toolbox.api)
    implementation(libs.androidx.webkit)
    implementation(libs.coil.compose)
    implementation(libs.serialization.json)
    implementation(projects.features.callnative.api)
    api(projects.features.call.api)

    testCommonDependencies(libs, true)
    testImplementation(projects.libraries.featureflag.test)
    testImplementation(projects.libraries.preferences.test)
    testImplementation(projects.libraries.matrix.test)
    testImplementation(projects.libraries.matrixmedia.test)
    testImplementation(projects.libraries.push.test)
    testImplementation(projects.services.analytics.test)
    testImplementation(projects.services.appnavstate.impl)
    testImplementation(projects.services.appnavstate.test)
    testImplementation(projects.services.toolbox.test)
}

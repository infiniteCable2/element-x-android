import config.BuildTimeConfig
import extension.buildConfigFieldStr
import extension.testCommonDependencies

/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2022-2024 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */
plugins {
    id("io.element.android-library")
}

android {
    namespace = "io.element.android.appconfig"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        val lab = providers.gradleProperty("matrixAccountLab").orNull == "true"
        val pin = providers.gradleProperty("matrixAccountEndpointSha256").orNull.orEmpty()
        require(pin.isEmpty() || (!lab && pin.matches(Regex("[0-9a-f]{64}")))) {
            "Expected one lowercase SHA-256 digest of the HTTPS origin, newline and Matrix server name, without the lab flag"
        }
        buildConfigField("boolean", "MATRIX_ACCOUNT_LAB", lab.toString())
        buildConfigFieldStr(name = "MATRIX_ACCOUNT_ENDPOINT_SHA256", value = pin)
        buildConfigFieldStr(
            name = "URL_POLICY",
            value = if (isEnterpriseBuild) {
                BuildTimeConfig.URL_POLICY ?: ""
            } else {
                "https://element.io/cookie-policy"
            },
        )
        buildConfigFieldStr(
            name = "BUG_REPORT_URL",
            value = if (isEnterpriseBuild) {
                BuildTimeConfig.BUG_REPORT_URL ?: ""
            } else {
                "https://rageshakes.element.io/api/submit"
            },
        )
        buildConfigFieldStr(
            name = "BUG_REPORT_APP_NAME",
            value = if (isEnterpriseBuild) {
                BuildTimeConfig.BUG_REPORT_APP_NAME ?: ""
            } else {
                "element-x-android"
            },
        )
    }
}

dependencies {
    implementation(libs.androidx.annotationjvm)
    implementation(libs.androidx.corektx)
    implementation(projects.libraries.matrix.api)

    testCommonDependencies(libs)
}

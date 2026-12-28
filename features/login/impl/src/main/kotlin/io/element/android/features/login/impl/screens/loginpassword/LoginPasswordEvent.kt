/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2023-2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.login.impl.screens.loginpassword

import io.element.android.libraries.qrcode.MatrixLoginCode

sealed interface LoginPasswordEvent {
    class ConfirmScan(val credential: MatrixLoginCode) : LoginPasswordEvent
    data object Submit : LoginPasswordEvent
    data object ToggleFirstLogin : LoginPasswordEvent
    data object ClearError : LoginPasswordEvent
}

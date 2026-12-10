/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2024, 2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.messages.impl.attachments.preview

fun interface OnDoneListener {
    operator fun invoke()

    suspend fun saveDraft(
        media: io.element.android.libraries.mediaviewer.api.local.LocalMedia,
        caption: String?,
        config: io.element.android.libraries.mediaupload.api.MediaOptimizationConfig,
    ): Unit = error("Draft editor is unavailable")
}

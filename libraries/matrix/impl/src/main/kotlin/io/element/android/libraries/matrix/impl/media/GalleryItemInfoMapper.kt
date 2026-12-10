/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.impl.media

import io.element.android.libraries.matrix.api.media.GalleryItemInfo
import org.matrix.rustcomponents.sdk.GalleryItemInfo as RustGalleryItemInfo
import org.matrix.rustcomponents.sdk.UploadSource as RustUploadSource

internal const val VIDEO_NOTE_EXTRA_CONTENT = """{"io.github.infinitecable2.video_note":{}}"""

fun GalleryItemInfo.map(): RustGalleryItemInfo = when (this) {
    is GalleryItemInfo.Image -> {
        RustGalleryItemInfo.Image(
            imageInfo = imageInfo.map(),
            source = RustUploadSource.File(file.path),
            caption = caption,
            formattedCaption = null,
            thumbnailSource = thumbnailFile?.path?.let(RustUploadSource::File),
        )
    }
    is GalleryItemInfo.Video -> {
        RustGalleryItemInfo.Video(
            extraContentJson = VIDEO_NOTE_EXTRA_CONTENT.takeIf { isVideoNote },
            videoInfo = videoInfo.map(),
            source = RustUploadSource.File(file.path),
            caption = caption,
            formattedCaption = null,
            thumbnailSource = thumbnailFile?.path?.let(RustUploadSource::File),
        )
    }
    is GalleryItemInfo.Audio -> {
        RustGalleryItemInfo.Audio(
            audioInfo = audioInfo.map(),
            extraContentJson = if (isVoiceMessage) """{"org.matrix.msc3245.voice":{}}""" else null,
            source = RustUploadSource.File(file.path),
            caption = caption,
            formattedCaption = null,
        )
    }
    is GalleryItemInfo.MediaFile -> {
        RustGalleryItemInfo.File(
            fileInfo = fileInfo.map(),
            source = RustUploadSource.File(file.path),
            caption = caption,
            formattedCaption = null,
        )
    }
}

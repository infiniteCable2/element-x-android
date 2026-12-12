/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.messages.impl.timeline.model.event

import io.element.android.libraries.htmlrenderer.api.DocumentNode
import io.element.android.libraries.matrix.api.media.MediaSource
import kotlinx.collections.immutable.ImmutableList
import io.element.android.libraries.matrix.api.media.OrderedMessagePart

data class TimelineItemAttachmentsContent(
    val body: String,
    val caption: String?,
    val formattedCaption: CharSequence?,
    val htmlCaption: String? = null,
    val captionTree: DocumentNode? = null,
    override val isEdited: Boolean,
    val attachments: ImmutableList<AttachmentItem>,
    val orderedParts: ImmutableList<OrderedMessagePart>? = null,
) : TimelineItemEventContent, TimelineItemEventMutableContent {
    override val type: String = "TimelineItemAttachmentsContent"

    val showCaption = caption != null

    val hasPreviews = attachments.any { it.thumbnailSource != null }
}

data class AttachmentItem(
    override val filename: String,
    override val mimeType: String,
    override val mediaSource: MediaSource,
    val thumbnailSource: MediaSource?,
    val fileSize: Long?,
    val formattedFileSize: String,
    val fileExtension: String,
    val caption: String? = null,
    val isVideoNote: Boolean = false,
    val aspectRatio: Float? = null,
    val videoDurationMs: Long = 0L,
) : TranscriptMedia

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import io.element.android.call.api.ElementCallController

// The published SDK exposes the call state transition but has no separate audio teardown wait.
internal suspend fun ElementCallController.awaitAssistantAudioRelease() = Unit

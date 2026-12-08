/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.content.Context
import io.element.android.features.assistant.api.OperatorTarget

interface AssistantConversationOpener {
    fun open(context: Context, target: OperatorTarget)
    fun openLocalTools(context: Context, target: OperatorTarget)
}

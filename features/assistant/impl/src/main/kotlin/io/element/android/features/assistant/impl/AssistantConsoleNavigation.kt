/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import android.app.Activity
import android.content.Context
import android.content.Intent
import io.element.android.features.assistant.api.ApprovalRef
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.SessionId

object AssistantConsoleNavigation {
    fun open(context: Context, account: SessionId, devices: Boolean = false) {
        context.startActivity(intent(context, account).putExtra("devices", devices))
    }

    fun invitation(context: Context, account: SessionId) {
        context.startActivity(intent(context, account).putExtra("invitation", true))
    }

    fun registration(context: Context, account: SessionId) {
        context.startActivity(intent(context, account).putExtra("matrixRegistration", true))
    }

    fun grants(context: Context, account: SessionId) {
        context.startActivity(intent(context, account).putExtra("matrixGrants", true))
    }

    fun matrixAccounts(context: Context, account: SessionId) {
        context.startActivity(intent(context, account).putExtra("matrixAccounts", true))
    }

    fun management(context: Context, account: SessionId, section: ManagementSection? = null) {
        context.startActivity(intent(context, account).putExtra("management", true).putExtra("section", section?.name))
    }

    fun inventory(context: Context, account: SessionId, sites: Boolean = false) {
        context.startActivity(intent(context, account).putExtra("inventory", true).putExtra("sites", sites))
    }

    fun pairing(context: Context, target: OperatorTarget, device: io.element.android.features.assistant.api.GatewayDevice) {
        val requestId = device.requestId ?: return
        context.startActivity(
            targetIntent(context, target)
                .putExtra("pairRequest", requestId)
                .putExtra("pairOwner", device.owner.name)
                .putExtra("pairDevice", device.id)
        )
    }

    fun review(context: Context, target: OperatorTarget, ref: ApprovalRef) {
        context.startActivity(
            targetIntent(context, target)
            .putExtra("request", ref.id)
            .putExtra("kind", ref.kind.wireValue)
        )
    }

    fun question(context: Context, target: OperatorTarget, id: String) {
        context.startActivity(targetIntent(context, target).putExtra("question", id))
    }

    private fun targetIntent(context: Context, target: OperatorTarget) = intent(context, target.account)
        .putExtra("room", target.room.value)
        .putExtra("peer", target.peer.value)
        .putExtra("device", target.device.value)

    private fun intent(context: Context, account: SessionId) =
        Intent(context, AssistantConsoleActivity::class.java).putExtra("account", account.value).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.AssistantOperatorSession
import io.element.android.features.assistant.api.GatewayDevice
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.features.assistant.api.PairingOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val NODE_STATUS = "device.pair.nodeStatus"
private val nodeIdPattern = Regex("[0-9a-f]{64}")

internal data class NodeReference(val target: OperatorTarget, val operator: String, val id: String)

internal fun GatewayDevice.nodeReference(target: OperatorTarget, operator: String?): NodeReference? {
    if (operator.isNullOrBlank() || id == operator || requestId != null || !nodeIdPattern.matches(id)) return null
    if (owner != PairingOwner.Node && "node" !in roles) return null
    return NodeReference(target, operator, id)
}

internal sealed interface NodeStatus {
    data object Checking : NodeStatus
    data object Unknown : NodeStatus
    data class Verified(val paired: Boolean, val connected: Boolean, val assigned: Boolean, val voice: Boolean) : NodeStatus
}

private fun JsonObject.flag(key: String) = when (this[key]) {
    JsonPrimitive(true) -> true
    JsonPrimitive(false) -> false
    else -> error("Invalid node status")
}

private fun JsonObject.verifiedStatus(ref: NodeReference): NodeStatus.Verified {
    check(keys == setOf("deviceId", "paired", "connected", "assigned", "voice"))
    check(this["deviceId"] == JsonPrimitive(ref.id))
    val state = NodeStatus.Verified(flag("paired"), flag("connected"), flag("assigned"), flag("voice"))
    check(!state.connected || state.paired)
    check(!state.voice || state.paired && state.assigned)
    return state
}

internal sealed interface InventoryLink {
    class Pending(
        val reference: NodeReference,
        val state: State,
        private val reviewConsumed: Boolean = state == State.Assigned,
    ) : InventoryLink {
        enum class State { AwaitingPairing, Paired, Assigned, Unavailable }
        val pairingConfirmed: Boolean get() = state == State.Paired || state == State.Assigned
        val mayResume: Boolean get() = !reviewConsumed && (state == State.AwaitingPairing || state == State.Unavailable)

        // A confirmed assignment consumes this attempt. A later outage clears the
        // visible status, but only a new setup can make this action available again.
        fun afterStatus(status: NodeStatus.Verified?): Pending? {
            val next = when {
                status?.paired == true && status.assigned -> State.Assigned
                status?.paired == true -> State.Paired
                state == State.AwaitingPairing -> State.AwaitingPairing
                status == null -> State.Unavailable
                else -> return null
            }
            return Pending(reference, next, reviewConsumed || next == State.Assigned)
        }
    }
}

// A match expires with this exact inventory read, even if a later read has the same revision.
internal class InventoryMatch(
    private val source: PersonalInventory,
    private val item: InventoryItem,
    val connected: Boolean,
) : InventoryLink {
    fun forStock(stock: PersonalInventory): InventoryItem? = item.takeIf { stock === source }
}

internal suspend fun AssistantOperatorSession.readInventoryLink(
    ref: NodeReference,
    stock: PersonalInventory,
    previous: InventoryLink.Pending = InventoryLink.Pending(ref, InventoryLink.Pending.State.Unavailable),
): InventoryLink? {
    if (previous.reference != ref) return null
    fun available() = NODE_STATUS in methods && LIST_INVENTORY in methods && operatorId == ref.operator
    if (!available() || !nodeIdPattern.matches(ref.id) || ref.operator.isBlank() || ref.id == ref.operator) return null
    val response = try {
        withTimeoutOrNull(4_000L) {
            request(NODE_STATUS, buildJsonObject {
                put("deviceId", ref.id)
                put("inventoryRevision", stock.revision)
            })
        }
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
    if (!available()) return null
    // A restart can invalidate the temporary receipt before the profile link is ready.
    // Keep only the address for an explicit recheck, never an old match or pairing claim.
    if (response == null) return previous.afterStatus(null)
    val reply = response as? JsonObject ?: return null
    val state = try {
        JsonObject(reply - "inventoryDeviceId").verifiedStatus(ref)
    } catch (_: IllegalStateException) {
        return null
    }
    if ("inventoryDeviceId" !in reply) {
        return previous.afterStatus(state)
    }
    if (!state.paired || !state.assigned) return null
    val id = (reply["inventoryDeviceId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val item = (stock.devices.asSequence() + stock.offers.asSequence()).singleOrNull { it.id == id } ?: return null
    if (item is DeviceOffer && (!stock.canAccept || UPDATE_INVENTORY !in methods)) return null
    return InventoryMatch(stock, item, connected = state.connected)
}

// A tap can reopen the owner's review, but cannot create another credential.
// Discard the acknowledgement after checking it. Only a fresh status read supplies UI state.
internal suspend fun AssistantOperatorSession.resumeNodeReview(ref: NodeReference) {
    check(personalNodeSetup && operatorId == ref.operator && ref.operator.isNotBlank())
    check(nodeIdPattern.matches(ref.id) && ref.id != ref.operator && NODE_SETUP in methods && NODE_STATUS in methods)
    val parameters = buildJsonObject {
        put("deviceId", ref.id)
        put("resume", true)
    }
    val acknowledgement = request(NODE_SETUP, parameters)
    check(acknowledgement == buildJsonObject {
        put("deviceId", ref.id)
        put("resumed", true)
    })
    check(operatorId == ref.operator && personalNodeSetup && NODE_STATUS in methods && NODE_SETUP in methods)
}

// Read back only the same operator, target and public key fingerprint. Never retry setup here.
internal suspend fun AssistantOperatorAccess.readNodeStatus(ref: NodeReference, onDenied: () -> Unit = {}): NodeStatus {
    suspend fun matches() = currentTarget(ref.target.account) == ref.target && isPaired(ref.target)
    return try {
        check(nodeIdPattern.matches(ref.id) && ref.operator.isNotBlank() && ref.id != ref.operator && matches())
        val result = withSession(ref.target) { session ->
            check(session.operatorId == ref.operator && NODE_STATUS in session.methods)
            val reply = session.request(NODE_STATUS, buildJsonObject { put("deviceId", ref.id) }) as JsonObject
            reply.verifiedStatus(ref)
        }
        check(matches())
        result
    } catch (_: NodeStatusDenied) {
        currentCoroutineContext().ensureActive()
        onDenied()
        NodeStatus.Unknown
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        NodeStatus.Unknown
    } catch (_: Exception) {
        NodeStatus.Unknown
    }
}

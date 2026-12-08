/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class GatewayDevice(
    val id: String,
    val name: String,
    val owner: PairingOwner,
    val roles: List<String>,
    val permissions: List<String>,
    val connected: Boolean,
    val wakeable: Boolean?,
    val requestId: String? = null,
    val publicKey: String? = null,
    val revision: String? = null,
    val scopes: List<String> = emptyList(),
    val commands: List<String> = emptyList(),
    val capabilities: List<String> = emptyList(),
    val devicePermissions: Map<String, Boolean> = emptyMap(),
)

enum class PairingOwner(val prefix: String, val idField: String) {
    Device("device.pair", "deviceId"),
    Node("node.pair", "nodeId"),
}

data class GatewayDevices(
    val nodes: List<GatewayDevice>,
    val paired: List<GatewayDevice>,
    val pending: List<GatewayDevice>,
)

class DeviceAdministration(private val session: AssistantOperatorSession) {
    suspend fun list(): GatewayDevices {
        val nodes = if ("node.list" in session.methods) {
            rows(session.request("node.list", buildJsonObject {}) as JsonObject, "nodes", PairingOwner.Node)
        } else {
            emptyList()
        }
        val paired = mutableListOf<GatewayDevice>()
        val pending = mutableListOf<GatewayDevice>()
        for (owner in PairingOwner.entries) {
            val method = "${owner.prefix}.list"
            if (method !in session.methods) continue
            val result = session.request(method, buildJsonObject {}) as JsonObject
            paired += rows(result, "paired", owner)
            pending += rows(result, "pending", owner)
        }
        return GatewayDevices(nodes, paired, pending)
    }

    suspend fun decide(shown: GatewayDevice, allow: Boolean) {
        val requestId = requireNotNull(shown.requestId)
        val owner = shown.owner
        val current = session.request("${owner.prefix}.list", buildJsonObject {}) as JsonObject
        // Pairing retries can refresh the same request ID with different access.
        require(rows(current, "pending", owner).singleOrNull { it.requestId == requestId } == shown)
        val method = "${owner.prefix}.${if (allow) "approve" else "reject"}"
        session.request(method, buildJsonObject { put("requestId", requestId) })
    }

    suspend fun remove(device: GatewayDevice) {
        require(device.requestId == null)
        session.request("${device.owner.prefix}.remove", buildJsonObject { put(device.owner.idField, device.id) })
    }

    suspend fun revokeNodeToken(device: GatewayDevice) {
        require(device.requestId == null && device.owner == PairingOwner.Device && device.id == session.operatorId && "node" in device.roles)
        session.request("device.token.revoke", buildJsonObject {
            put("deviceId", device.id)
            put("role", "node")
        })
    }

    suspend fun rename(device: GatewayDevice, name: String) {
        val label = name.trim()
        require(device.requestId == null && label.length in 1..64)
        val isNode = device.owner == PairingOwner.Node
        session.request(if (isNode) "node.rename" else "device.pair.rename", buildJsonObject {
            put(device.owner.idField, device.id)
            put(if (isNode) "displayName" else "label", label)
        })
    }

    private fun rows(payload: JsonObject, key: String, owner: PairingOwner): List<GatewayDevice> =
        (payload.getValue(key) as JsonArray).map { raw ->
            val row = raw as JsonObject
            val id = requireNotNull(row.string(owner.idField)).also { require(it.isNotBlank()) }
            val surface = row["nodeSurface"] as? JsonObject ?: row
            val scopes = row.strings("scopes").sorted()
            val commands = surface.strings("commands").sorted()
            val capabilities = surface.strings("caps").sorted()
            val declared = (surface["permissions"] as? JsonObject).orEmpty().mapValues { (_, value) ->
                require(value == JsonPrimitive(true) || value == JsonPrimitive(false))
                value == JsonPrimitive(true)
            }
            GatewayDevice(
                id = id,
                name = row.string("operatorLabel") ?: row.string("label") ?: row.string("displayName") ?: id,
                owner = owner,
                roles = (row.strings("roles") + listOfNotNull(row.string("role"))).distinct().sorted(),
                permissions = (scopes + capabilities + commands).distinct().sorted(),
                revision = row.string("revision"),
                scopes = scopes,
                commands = commands,
                capabilities = capabilities,
                devicePermissions = declared,
                connected = row["connected"] == JsonPrimitive(true),
                wakeable = when (row["wakeable"]) {
                    JsonPrimitive(true) -> true
                    JsonPrimitive(false) -> false
                    else -> null
                },
                requestId = if (key == "pending") requireNotNull(row.string("requestId")) else null,
                publicKey = row.string("publicKey"),
            )
        }

    private fun JsonObject.strings(key: String) = this[key]?.let { value ->
        (value as JsonArray).map { requireNotNull((it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content) }
    }.orEmpty()
}

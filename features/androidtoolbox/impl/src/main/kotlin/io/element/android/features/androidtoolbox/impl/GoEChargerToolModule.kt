/* SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial. */

package io.element.android.features.androidtoolbox.impl

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolDefinition
import io.element.android.features.androidtoolbox.api.AndroidToolLauncher
import io.element.android.features.androidtoolbox.api.AndroidToolModule
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.openclaw.devices.network.plugin.goe.GoEChargerProfile
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@ContributesIntoSet(AppScope::class)
class GoEChargerToolModule @Inject constructor(
    private val network: GoEChargerNetwork,
    private val preferences: AppPreferencesStore,
) : AndroidToolModule {
    override val capability = AndroidToolCapabilities.NETWORK
    override val definitions = listOf(
        AndroidToolDefinition(
            AndroidToolCapabilities.NETWORK_DEVICE_READ,
            "Find the go-e charger approved in Element on the current Wi-Fi network and read its address and charging status.",
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", JsonObject(emptyMap()))
            },
            enabledWithLegacyGroup = true,
        ),
        AndroidToolDefinition(
            AndroidToolCapabilities.NETWORK_DEVICE_READ_V2,
            "Read charging status for an explicitly approved go-e device key in the current approved Wi-Fi network.",
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("required", buildJsonArray {
                    add("plugin")
                    add("deviceKey")
                })
                put("properties", buildJsonObject {
                    put("plugin", buildJsonObject { put("const", GoEChargerProfile.PLUGIN_ID) })
                    put("deviceKey", buildJsonObject {
                        put("type", "string")
                        put("pattern", "^[0-9]{6}$")
                    })
                })
            },
            enabledWithLegacyGroup = true,
        ),
    )

    override fun isAvailable(launcher: AndroidToolLauncher) = network.availabilityFailure() == null
    override fun executionUnavailable(launcher: AndroidToolLauncher) = network.availabilityFailure()

    override suspend fun execute(
        command: String,
        params: JsonObject,
        launcher: AndroidToolLauncher,
        grants: suspend () -> Set<String>,
    ): AndroidToolResult {
        val legacy = command == AndroidToolCapabilities.NETWORK_DEVICE_READ
        val requested = if (legacy) {
            if (params.isNotEmpty()) return invalidParams()
            null
        } else {
            if (command != AndroidToolCapabilities.NETWORK_DEVICE_READ_V2 || params.keys != setOf("plugin", "deviceKey") ||
                params["plugin"] != JsonPrimitive(GoEChargerProfile.PLUGIN_ID)
            ) return invalidParams()
            (params["deviceKey"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { validGoESerial(it) == it }
                ?: return invalidParams()
        }
        val selections = preferences.getAssistantChatFlow()
        val chat = selections.first()
            ?: return goEFailure(AndroidToolResult.Reason.NOT_AUTHORIZED)
        if (!chat.voiceEnabled || !chat.networkNodeEnabled || AndroidToolCapabilities.NETWORK !in chat.toolCapabilities) {
            return goEFailure(AndroidToolResult.Reason.NOT_AUTHORIZED)
        }
        val serial = requested ?: chat.goEChargerSerials.singleOrNull()
        if (serial == null || validGoESerial(serial) != serial) return goEFailure(AndroidToolResult.Reason.GO_E_TARGET_REQUIRED)
        if (serial !in chat.goEChargerSerials) return goEFailure(AndroidToolResult.Reason.GO_E_DEVICE_NOT_APPROVED)
        fun hasDeviceGrant(selection: AssistantChat?) = selection?.hasSameTargetAs(chat) == true &&
            selection.voiceEnabled && selection.networkNodeEnabled && AndroidToolCapabilities.NETWORK in selection.toolCapabilities &&
            serial in selection.goEChargerSerials && (!legacy || selection.goEChargerSerials.size == 1)
        if (!hasDeviceGrant(chat)) return goEFailure(AndroidToolResult.Reason.NOT_AUTHORIZED)
        val connection = network.wifi.current()
        val accessPoint = connection?.accessPoint
            ?: return network.availabilityFailure() ?: goEFailure(AndroidToolResult.Reason.GO_E_WIFI_UNAVAILABLE)
        if (accessPoint.key !in chat.approvedWifiAccessPoints) return goEFailure(AndroidToolResult.Reason.GO_E_WIFI_NOT_APPROVED)
        val link = GoEChargerNetwork.Binding(serial, connection)
        fun isConfigured(selection: AssistantChat?) = hasDeviceGrant(selection) && accessPoint.key in selection?.approvedWifiAccessPoints.orEmpty()
        suspend fun revocation(): AndroidToolResult.Failure? {
            if (AndroidToolCapabilities.NETWORK !in grants() || !isConfigured(selections.first())) {
                return goEFailure(AndroidToolResult.Reason.NOT_AUTHORIZED)
            }
            return if (network.isCurrent(link)) null else network.availabilityFailure() ?: goEFailure(AndroidToolResult.Reason.GO_E_WIFI_CHANGED)
        }
        suspend fun allowed() = revocation() == null
        revocation()?.let { return it }
        val result = coroutineScope {
            val revoked = async { selections.first { !isConfigured(it) } }
            val changedWifi = async { network.wifi.connection.first { it != connection } }
            val read = async { network.read(link, ::allowed) }
            try {
                select {
                    revoked.onAwait { goEFailure(AndroidToolResult.Reason.NOT_AUTHORIZED) }
                    changedWifi.onAwait { goEFailure(AndroidToolResult.Reason.GO_E_WIFI_CHANGED) }
                    read.onAwait { it }
                }
            } finally {
                revoked.cancel()
                changedWifi.cancel()
                read.cancel()
            }
        }
        revocation()?.let { return it }
        return if (result is AndroidToolResult.Success) {
            val payload = if (legacy) result.payload else JsonObject(result.payload + ("deviceKey" to JsonPrimitive(serial)))
            result.copy(payload = payload, canDisclose = ::allowed)
        } else {
            result
        }
    }

    private fun invalidParams() = AndroidToolResult.Failure(
        AndroidToolResult.Reason.INVALID_PARAMS,
        "Use an approved go-e device key with the named network command.",
    )
}

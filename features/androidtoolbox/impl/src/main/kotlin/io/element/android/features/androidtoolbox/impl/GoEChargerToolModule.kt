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
import io.openclaw.devices.network.plugin.goe.GoEChargeOperations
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
            "Find charger; read IP/status",
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", JsonObject(emptyMap()))
            },
            requiresForeground = false,
            activityLabel = R.string.screen_tool_activity_charger_read,
            enabledWithLegacyGroup = true,
            nodePluginId = GoEChargerProfile.PLUGIN_ID,
        ),
        deviceDefinition(
            AndroidToolCapabilities.NETWORK_DEVICE_READ_V2,
            "Charger status",
            R.string.screen_tool_activity_charger_read,
            legacyGroup = true,
        ),
        deviceDefinition(
            GoEChargeOperations.HISTORY_COMMAND,
            "Completed charges",
            R.string.screen_tool_activity_charger_history,
            legacyGroup = true,
            history = true,
            selectionCommand = AndroidToolCapabilities.NETWORK_DEVICE_READ_V2,
        ),
        deviceDefinition(
            GoEChargeOperations.STOP_COMMAND,
            "Stop request; confirm on unlocked phone",
            R.string.screen_tool_activity_charger_stop,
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
        val history = command == GoEChargeOperations.HISTORY_COMMAND
        val definition = definitions.firstOrNull { it.command == command } ?: return invalidParams()
        val historyRequest = try {
            if (history) GoEChargeOperations.parseHistoryRequest(params.primitiveFields()) else null
        } catch (_: IllegalArgumentException) {
            return invalidParams()
        }
        val requested = try {
            when (command) {
                AndroidToolCapabilities.NETWORK_DEVICE_READ -> if (params.isEmpty()) null else return invalidParams()
                AndroidToolCapabilities.NETWORK_DEVICE_READ_V2, GoEChargeOperations.STOP_COMMAND -> GoEChargeOperations.parseStopKey(params.primitiveFields())
                GoEChargeOperations.HISTORY_COMMAND -> checkNotNull(historyRequest).deviceKey()
                else -> return invalidParams()
            }
        } catch (_: IllegalArgumentException) {
            return invalidParams()
        }
        val selections = preferences.getAssistantChatFlow()
        val chat = selections.first()
            ?: return goEFailure(AndroidToolResult.Reason.NOT_AUTHORIZED)
        fun granted(values: Set<String>) = AndroidToolCapabilities.allows(capability, definition, values)
        if (!chat.networkNodeEnabled || !chat.networkAccessAllowed || !granted(chat.toolCapabilities)) {
            return goEFailure(AndroidToolResult.Reason.NOT_AUTHORIZED)
        }
        val serial = requested ?: chat.goEChargerSerials.singleOrNull()
        if (serial == null || validGoESerial(serial) != serial) return goEFailure(AndroidToolResult.Reason.GO_E_TARGET_REQUIRED)
        if (serial !in chat.goEChargerSerials) return goEFailure(AndroidToolResult.Reason.GO_E_DEVICE_NOT_APPROVED)
        fun hasDeviceGrant(selection: AssistantChat?) = selection?.hasSameTargetAs(chat) == true &&
            selection.networkNodeEnabled && selection.networkAccessAllowed && granted(selection.toolCapabilities) &&
            serial in selection.goEChargerSerials && (!legacy || selection.goEChargerSerials.size == 1)
        if (!hasDeviceGrant(chat)) return goEFailure(AndroidToolResult.Reason.NOT_AUTHORIZED)
        val connection = network.wifi.current()
        val accessPoint = connection?.accessPoint
            ?: return network.availabilityFailure() ?: goEFailure(AndroidToolResult.Reason.GO_E_WIFI_UNAVAILABLE)
        if (accessPoint.key !in chat.approvedWifiAccessPoints) return goEFailure(AndroidToolResult.Reason.GO_E_WIFI_NOT_APPROVED)
        val link = GoEChargerNetwork.Binding(serial, connection)
        fun isConfigured(selection: AssistantChat?) = hasDeviceGrant(selection) && accessPoint.key in selection?.approvedWifiAccessPoints.orEmpty()
        suspend fun revocation(): AndroidToolResult.Failure? {
            if (!granted(grants()) || !isConfigured(selections.first())) {
                return goEFailure(AndroidToolResult.Reason.NOT_AUTHORIZED)
            }
            return if (network.isCurrent(link)) null else network.availabilityFailure() ?: goEFailure(AndroidToolResult.Reason.GO_E_WIFI_CHANGED)
        }
        suspend fun allowed() = revocation() == null
        revocation()?.let { return it }
        val result = coroutineScope {
            val revoked = async { selections.first { !isConfigured(it) } }
            val changedWifi = async { network.wifi.connection.first { it != connection } }
            val operation = async {
                when (command) {
                    GoEChargeOperations.HISTORY_COMMAND -> network.history(link, checkNotNull(historyRequest), ::allowed)
                    GoEChargeOperations.STOP_COMMAND -> network.stopCharging(link, { launcher.confirmChargerStop(serial) }, ::allowed)
                    else -> network.read(link, ::allowed, telemetry = !legacy)
                }
            }
            try {
                select {
                    revoked.onAwait { goEFailure(AndroidToolResult.Reason.NOT_AUTHORIZED) }
                    changedWifi.onAwait { goEFailure(AndroidToolResult.Reason.GO_E_WIFI_CHANGED) }
                    operation.onAwait { it }
                }
            } finally {
                revoked.cancel()
                changedWifi.cancel()
                operation.cancel()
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

private fun deviceDefinition(
    command: String,
    description: String,
    activityLabel: Int,
    legacyGroup: Boolean = false,
    history: Boolean = false,
    selectionCommand: String? = null,
) = AndroidToolDefinition(
    command,
    description,
    buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        put("required", buildJsonArray {
            add("plugin")
            add("deviceKey")
            if (history) add("limit")
        })
        put("properties", buildJsonObject {
            put("plugin", buildJsonObject { put("const", GoEChargerProfile.PLUGIN_ID) })
            put("deviceKey", buildJsonObject {
                put("type", "string")
                put("pattern", "^[0-9]{6}$")
            })
            if (history) {
                put("limit", integerRange(1, 20))
                put("offset", integerRange(0, 9_007_199_254_740_971L))
                put("from", integerRange(-8_640_000_000_000_000L, 8_640_000_000_000_000L))
                put("to", integerRange(-8_640_000_000_000_000L, 8_640_000_000_000_000L))
            }
        })
    },
    // The charger stop has its own local confirmation, including on a verified profile link.
    requiresForeground = false,
    activityLabel = activityLabel,
    enabledWithLegacyGroup = legacyGroup,
    selectionCommand = selectionCommand,
    nodePluginId = GoEChargerProfile.PLUGIN_ID,
)

private fun integerRange(minimum: Long, maximum: Long) = buildJsonObject {
    put("type", "integer")
    put("minimum", minimum)
    put("maximum", maximum)
}

/* SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial. */

package io.element.android.features.androidtoolbox.impl

import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AndroidToolResult.Reason
import io.element.android.features.androidtoolbox.api.ChargerStopConfirmation
import io.openclaw.devices.network.plugin.goe.GoEChargeOperations
import io.openclaw.devices.network.plugin.goe.GoEChargeOperations.StopState
import io.openclaw.devices.network.plugin.goe.GoEChargerProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.ZoneId
import kotlin.coroutines.resume

internal sealed interface GoEJsonResult {
    data class Received(val data: JsonObject) : GoEJsonResult
    data class Failed(val error: AndroidToolResult.Failure) : GoEJsonResult
}

internal suspend fun Call.readGoEJson(maxBytes: Long): GoEJsonResult = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { continuation.resume(GoEJsonResult.Failed(goEHttpFailure(e))) }

        override fun onResponse(call: Call, response: Response) {
            val result = response.use { readGoEJsonResponse(it, maxBytes) }
            continuation.resume(result)
        }
    })
}

// A normal JsonObject keeps only the last occurrence. Match the station's
// single-field checks before the values are used for identification or control.
private object GoEFields : DeserializationStrategy<JsonObject> {
    private val element = JsonElement.serializer()
    override val descriptor = MapSerializer(String.serializer(), element).descriptor

    override fun deserialize(decoder: Decoder): JsonObject = decoder.decodeStructure(descriptor) {
        val fields = mutableMapOf<String, JsonElement>()
        val repeated = mutableSetOf<String>()
        while (true) {
            val index = decodeElementIndex(descriptor)
            if (index == CompositeDecoder.DECODE_DONE) break
            val key = decodeStringElement(descriptor, index)
            val valueIndex = decodeElementIndex(descriptor)
            require(valueIndex == index + 1)
            val value = decodeSerializableElement(descriptor, valueIndex, element)
            if (fields.put(key, value) != null) repeated.add(key)
        }
        for (key in repeated) fields.remove(key)
        JsonObject(fields)
    }
}

internal fun readGoEJsonResponse(response: Response, maxBytes: Long): GoEJsonResult {
    if (!response.isSuccessful) return GoEJsonResult.Failed(goEFailure(Reason.GO_E_HTTP_REJECTED))
    val data = try {
        val source = response.body.source()
        if (source.request(maxBytes + 1)) return GoEJsonResult.Failed(goEFailure(Reason.GO_E_INVALID_RESPONSE))
        Json.decodeFromString(GoEFields, source.readUtf8())
    } catch (error: IOException) {
        return GoEJsonResult.Failed(goEHttpFailure(error))
    } catch (_: IllegalArgumentException) {
        null
    } ?: return GoEJsonResult.Failed(goEFailure(Reason.GO_E_INVALID_RESPONSE))
    return GoEJsonResult.Received(data)
}

internal suspend fun GoEChargerNetwork.history(
    link: GoEChargerNetwork.Binding,
    query: GoEChargeOperations.HistoryRequest,
    authorized: suspend () -> Boolean,
): AndroidToolResult = performOnVerifiedCharger(link, authorized) { address ->
    val local = requestLocal(link, address, GoEChargerNetwork.LocalRequest.HistoryExport, authorized)
    if (local is GoEJsonResult.Failed) return@performOnVerifiedCharger local.error
    val status = (local as GoEJsonResult.Received).data.primitiveFields()
    if (!GoEChargerProfile.confirmsIdentity(link.serial, status["sse"] as? String)) {
        return@performOnVerifiedCharger goEFailure(Reason.GO_E_IDENTITY_MISMATCH)
    }
    val until = System.currentTimeMillis()
    // Keep the end bound at the present so a session starting before query.to may finish after it.
    val since = query.from()?.let { (it - 1).coerceAtLeast(0) } ?: 0L
    if (since >= until) return@performOnVerifiedCharger historyReply(query, JsonArray(emptyList()))
    val export = try {
        GoEChargeOperations.historyUri(status["dll"] as? String, since, until, ZoneId.systemDefault())
    } catch (_: IllegalArgumentException) {
        return@performOnVerifiedCharger goEFailure(Reason.GO_E_HISTORY_UNAVAILABLE)
    }
    if (!authorized() || !isCurrent(link)) return@performOnVerifiedCharger goEFailure(Reason.NOT_AUTHORIZED)
    val client = goEHttpClient(timeout = 9_000)
        .socketFactory(link.network.socketFactory)
        .dns { host -> link.network.getAllByName(host).toList() }
        .build()
    try {
        val request = Request.Builder().url(export.toASCIIString()).header("Accept", "application/json").build()
        val history = client.newCall(request).readGoEJson(maxBytes = 2L * 1024 * 1024)
        val rows = (history as? GoEJsonResult.Received)?.data?.get("data") as? JsonArray
            ?: return@performOnVerifiedCharger goEFailure(Reason.GO_E_HISTORY_UNAVAILABLE)
        withContext(Dispatchers.Default) { historyReply(query, rows) }
    } finally {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}

internal fun historyReply(query: GoEChargeOperations.HistoryRequest, rows: JsonArray): AndroidToolResult.Success {
    val fields = setOf("startUnix", "endUnix", "energy", "seconds_charged", "still_running")
    val sessions = rows.mapNotNull { (it as? JsonObject)?.primitiveFields(fields) }
    return AndroidToolResult.Success(GoEChargeOperations.historyPage(query, sessions).toJsonValue() as JsonObject)
}

internal suspend fun GoEChargerNetwork.stopCharging(
    link: GoEChargerNetwork.Binding,
    confirm: suspend () -> ChargerStopConfirmation,
    authorized: suspend () -> Boolean,
): AndroidToolResult = performOnVerifiedCharger(link, authorized) { address ->
    stopVerifiedCharger(
        deviceKey = link.serial,
        confirm = confirm,
        authorized = authorized,
        request = { action, allowed -> requestLocal(link, address, action, allowed) },
    )
}

internal suspend fun stopVerifiedCharger(
    deviceKey: String,
    confirm: suspend () -> ChargerStopConfirmation,
    authorized: suspend () -> Boolean,
    request: suspend (GoEChargerNetwork.LocalRequest, suspend () -> Boolean) -> GoEJsonResult,
): AndroidToolResult {
    val before = request(GoEChargerNetwork.LocalRequest.StopStatus, authorized)
    if (before is GoEJsonResult.Failed) return before.error
    when (GoEChargeOperations.stopState(deviceKey, (before as GoEJsonResult.Received).data.primitiveFields())) {
        StopState.ALREADY_STOPPED -> return stopReply(deviceKey, "alreadyStopped")
        StopState.UNCONFIRMED -> return stopReply(deviceKey, "unconfirmed")
        StopState.CHARGING -> Unit
    }
    val approval = when (val decision = confirm()) {
        ChargerStopConfirmation.Declined -> return goEFailure(Reason.GO_E_STOP_DECLINED)
        ChargerStopConfirmation.Expired, ChargerStopConfirmation.Unavailable -> return goEFailure(Reason.GO_E_CONFIRMATION_EXPIRED)
        is ChargerStopConfirmation.Approved -> decision
    }
    suspend fun stillApproved() = approval.isCurrent() && authorized()
    try {
        if (!stillApproved()) return goEFailure(Reason.GO_E_CONFIRMATION_EXPIRED)
        val latest = request(GoEChargerNetwork.LocalRequest.StopStatus, ::stillApproved)
        val latestState = (latest as? GoEJsonResult.Received)?.data?.let { GoEChargeOperations.stopState(deviceKey, it.primitiveFields()) }
        if (latestState == StopState.ALREADY_STOPPED) return stopReply(deviceKey, "alreadyStopped")
        if (latestState != StopState.CHARGING) return stopReply(deviceKey, "unconfirmed")
        if (!stillApproved()) return goEFailure(Reason.GO_E_CONFIRMATION_EXPIRED)
        request(GoEChargerNetwork.LocalRequest.Stop, ::stillApproved)
        val checked = request(GoEChargerNetwork.LocalRequest.StopStatus, ::stillApproved)
        val confirmed = (checked as? GoEJsonResult.Received)?.data?.let { GoEChargeOperations.confirmsStop(deviceKey, it.primitiveFields()) } == true
        return stopReply(deviceKey, if (confirmed) "stopped" else "unconfirmed")
    } finally {
        approval.release()
    }
}

private fun stopReply(deviceKey: String, status: String) = AndroidToolResult.Success(buildJsonObject {
    put("deviceKey", deviceKey)
    put("stopState", status)
})

internal fun JsonObject.primitiveFields(fields: Set<String> = keys): Map<String, Any?> = filterKeys { it in fields }.mapValues { (_, value) ->
    val primitive = value as? JsonPrimitive
    when {
        primitive == null || primitive == JsonNull -> null
        primitive.isString -> primitive.content
        else -> primitive.booleanOrNull ?: primitive.longOrNull ?: primitive.doubleOrNull
    }
}

private fun Any?.toJsonValue(): JsonElement = when (this) {
    null -> JsonNull
    is String -> JsonPrimitive(this)
    is Boolean -> JsonPrimitive(this)
    is Number -> JsonPrimitive(this)
    is Map<*, *> -> JsonObject(entries.associate { (key, value) -> (key as String) to value.toJsonValue() })
    is Iterable<*> -> JsonArray(map { it.toJsonValue() })
    else -> error("Unexpected go-e contract reply field")
}

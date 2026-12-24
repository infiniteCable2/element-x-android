/* SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial. */

package io.element.android.features.androidtoolbox.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.androidtoolbox.api.AndroidToolCapabilities
import io.element.android.features.androidtoolbox.api.AndroidToolResult
import io.element.android.features.androidtoolbox.api.AndroidToolResult.Reason
import io.element.android.features.androidtoolbox.api.ChargerStopConfirmation
import io.element.android.features.androidtoolbox.impl.GoEChargerNetwork.LocalRequest
import io.openclaw.devices.network.plugin.goe.GoEChargeOperations
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test

class GoEDeviceActionsTest {
    @Test
    fun `declining or expiring confirmation cannot send a write`() = runTest {
        for ((answer, reason) in listOf(
            ChargerStopConfirmation.Declined to Reason.GO_E_STOP_DECLINED,
            ChargerStopConfirmation.Expired to Reason.GO_E_CONFIRMATION_EXPIRED,
        )) {
            val request = Requests(status(car = 2))
            val outcome = stopVerifiedCharger("000123", { answer }, { true }, request::execute)
            assertThat((outcome as AndroidToolResult.Failure).reason).isEqualTo(reason)
            assertThat(request.actions).containsExactly(LocalRequest.StopStatus)
        }
    }

    @Test
    fun `reusing an address for another charger does not allow a write after local approval`() = runTest {
        val request = Requests(status(car = 2), status(car = 2, serial = "000124"))
        val outcome = stopVerifiedCharger("000123", { ChargerStopConfirmation.Approved { true } }, { true }, request::execute)
        assertThat((outcome as AndroidToolResult.Success).payload["stopState"]).isEqualTo(JsonPrimitive("unconfirmed"))
        assertThat(request.actions).containsExactly(LocalRequest.StopStatus, LocalRequest.StopStatus)
    }

    @Test
    fun `a revoked window or WiFi grant after approval prevents the write`() = runTest {
        var visible = true
        var approvalsReleased = 0
        val request = Requests(status(car = 2), status(car = 2))
        val outcome = stopVerifiedCharger(
            "000123", { ChargerStopConfirmation.Approved(release = { approvalsReleased++ }) { visible } }, { true },
        ) { action, authorized ->
            request.execute(action, authorized).also {
                if (request.actions.size == 2) visible = false
            }
        }
        assertThat((outcome as AndroidToolResult.Failure).reason).isEqualTo(Reason.GO_E_CONFIRMATION_EXPIRED)
        assertThat(request.actions).containsExactly(LocalRequest.StopStatus, LocalRequest.StopStatus)
        assertThat(approvalsReleased).isEqualTo(1)
    }

    @Test
    fun `cancelling the invocation releases the local approval while checking the charger`() = runTest {
        val checking = CompletableDeferred<Unit>()
        var approvalsReleased = 0
        var requests = 0
        val stop = async {
            stopVerifiedCharger(
                "000123", { ChargerStopConfirmation.Approved(release = { approvalsReleased++ }) { true } }, { true },
            ) { action, _ ->
                assertThat(action).isEqualTo(LocalRequest.StopStatus)
                if (++requests == 2) {
                    checking.complete(Unit)
                    awaitCancellation()
                }
                status(car = 2)
            }
        }
        checking.await()
        stop.cancelAndJoin()
        assertThat(requests).isEqualTo(2)
        assertThat(approvalsReleased).isEqualTo(1)
    }

    @Test
    fun `approval issues one write and requires the verified charger to report stopped`() = runTest {
        for ((lastStatus, expected) in listOf(status(car = 1, forced = true) to "stopped", status(car = 2) to "unconfirmed")) {
            val timedOut = GoEJsonResult.Failed(goEFailure(Reason.GO_E_HTTP_TIMEOUT))
            val request = Requests(status(car = 2), status(car = 2), timedOut, lastStatus)
            val outcome = stopVerifiedCharger("000123", { ChargerStopConfirmation.Approved { true } }, { true }, request::execute)
            assertThat((outcome as AndroidToolResult.Success).payload["stopState"]).isEqualTo(JsonPrimitive(expected))
            assertThat(request.actions).containsExactly(
                LocalRequest.StopStatus, LocalRequest.StopStatus, LocalRequest.Stop, LocalRequest.StopStatus,
            ).inOrder()
        }
    }

    @Test
    fun `an already stopped charger does not prompt or write`() = runTest {
        val request = Requests(status(car = 4))
        val outcome = stopVerifiedCharger("000123", { error("Already stopped") }, { true }, request::execute)
        assertThat((outcome as AndroidToolResult.Success).payload["stopState"]).isEqualTo(JsonPrimitive("alreadyStopped"))
        assertThat(request.actions).containsExactly(LocalRequest.StopStatus)
    }

    @Test
    fun `catalog command IDs agree with the shared contract and telemetry is allowlisted`() {
        assertThat(AndroidToolCapabilities.NETWORK_DEVICE_HISTORY).isEqualTo(GoEChargeOperations.HISTORY_COMMAND)
        assertThat(AndroidToolCapabilities.NETWORK_DEVICE_STOP).isEqualTo(GoEChargeOperations.STOP_COMMAND)
        val deviceStatus = Json.parseToJsonElement("""{"sse":"000123","car":2,"nrg":[1,2,3],"dll":"private","err":{"detail":"private"}}""") as JsonObject
        val legacy = checkNotNull(goEStatus(deviceStatus, "000123", "192.0.2.5"))
        assertThat(legacy).doesNotContainKey("telemetry")
        val detailed = checkNotNull(goEStatus(deviceStatus, "000123", "192.0.2.5", telemetry = true))
        assertThat((detailed["telemetry"] as JsonObject).keys).containsExactly("nrg")
        assertThat(detailed.toString()).doesNotContain("private")
    }

    @Test
    fun `history filters start before paging and shares only projected fields`() {
        val example = """
            [
              {"startUnix":1700000000100,"endUnix":1700000001800,"energy":3.5,"seconds_charged":"00:15:00","still_running":false,"link":"private"},
              {"startUnix":1700000000350,"endUnix":1700000002000,"energy":2,"still_running":false},
              {"startUnix":1700000000800,"endUnix":1700000002500,"energy":6,"still_running":true},
              {"startUnix":1700000001500,"endUnix":1700000003000,"energy":7,"still_running":false}
            ]
        """.trimIndent()
        val rows = Json.parseToJsonElement(example) as JsonArray
        val first = GoEChargeOperations.HistoryRequest("000123", 1, 0, 1_700_000_000_100L, 1_700_000_001_500L)
        val page = historyReply(first, rows).payload
        assertThat(page["hasMore"]).isEqualTo(JsonPrimitive(true))
        assertThat((page["sessions"] as JsonArray).single().toString()).contains("1700000000350")
        val next = historyReply(GoEChargeOperations.HistoryRequest("000123", 1, 1, first.from(), first.to()), rows).payload
        assertThat(next["hasMore"]).isEqualTo(JsonPrimitive(false))
        assertThat((next["sessions"] as JsonArray).single().toString()).contains("1700000000100")
        assertThat(next.toString()).doesNotContain("private")
    }

    private fun parsed(body: String): GoEJsonResult = Response.Builder()
        .request(Request.Builder().url("http://example.test").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("Local status")
        .body(body.toResponseBody())
        .build().use { readGoEJsonResponse(it, 8192L) }

    @Test
    fun `a conflicting second check after approval does not reach the stop command`() = runTest {
        for (body in listOf(
            """{"sse":"000124","sse":"000123","car":2}""",
            """{"sse":"000123","car":1,"car":2}""",
        )) {
            val request = Requests(status(2), parsed(body), status(2), status(1, forced = true))
            val outcome = stopVerifiedCharger("000123", { ChargerStopConfirmation.Approved { true } }, { true }, request::execute)
            assertThat(request.actions).containsExactly(LocalRequest.StopStatus, LocalRequest.StopStatus)
            assertThat((outcome as AndroidToolResult.Success).payload["stopState"]).isEqualTo(JsonPrimitive("unconfirmed"))
        }
    }

    @Test
    fun `ambiguous stop receipt cannot report success or cause another write`() = runTest {
        val receipt = parsed("""{"sse":"000123","car":1,"frc":1,"alw":true,"alw":false}""")
        val request = Requests(status(2), status(2), status(2), receipt)
        val outcome = stopVerifiedCharger("000123", { ChargerStopConfirmation.Approved { true } }, { true }, request::execute)
        assertThat((outcome as AndroidToolResult.Success).payload["stopState"]).isEqualTo(JsonPrimitive("unconfirmed"))
        assertThat(request.actions.count { it == LocalRequest.Stop }).isEqualTo(1)
    }

    @Test
    fun `history requires unambiguous fields but leaves nested rows intact`() {
        val fields = parsed("""{"sse":"000123","dll":"a","dll":"b","sse":"000123"}""") as GoEJsonResult.Received
        assertThat(fields.data.keys).containsNoneOf("dll", "sse")
        val history = parsed("""{"data":[{"startUnix":1},{"startUnix":2}]}""") as GoEJsonResult.Received
        assertThat(history.data["data"] as JsonArray).hasSize(2)
    }

    private fun status(car: Int, serial: String = "000123", forced: Boolean = false) = GoEJsonResult.Received(buildJsonObject {
        put("sse", serial)
        put("car", car)
        put("frc", if (forced) 1 else 0)
        put("alw", !forced)
    })

    private class Requests(vararg replies: GoEJsonResult) {
        val actions = mutableListOf<LocalRequest>()
        private val pending = ArrayDeque(replies.toList())

        suspend fun execute(action: LocalRequest, authorized: suspend () -> Boolean): GoEJsonResult {
            check(authorized())
            actions += action
            return pending.removeFirst()
        }
    }
}

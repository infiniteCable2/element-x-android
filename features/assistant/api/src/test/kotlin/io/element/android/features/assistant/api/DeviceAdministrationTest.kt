/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.api

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Test

class DeviceAdministrationTest {
    @Test
    fun `reading a sleeping node never wakes it and unknown capability stays unknown`() = runTest {
        val calls = mutableListOf<String>()
        val session = Native(setOf("node.list")) { method, _ ->
            calls += method
            """{"nodes":[{"nodeId":"sleep","connected":false,"wakeable":true},{"nodeId":"old","connected":false}]}"""
        }
        val devices = DeviceAdministration(session).list()
        assertThat(devices.nodes.map { it.wakeable }).containsExactly(true, null).inOrder()
        assertThat(calls).containsExactly("node.list")
    }

    @Test
    fun `same pending request with changed device permissions cannot be approved`() = runTest {
        val calls = mutableListOf<String>()
        val session = Native(setOf("node.pair.list", "node.pair.approve")) { method, _ ->
            calls += method
            val allowed = calls.size > 1
            """{"paired":[],"pending":[{"requestId":"r","nodeId":"n","caps":["location"],"permissions":{"fine":$allowed}}]}"""
        }
        val admin = DeviceAdministration(session)
        val shown = admin.list().pending.single()
        assertThat(runCatching { admin.decide(shown, true) }.isFailure).isTrue()
        assertThat(calls).containsExactly("node.pair.list", "node.pair.list").inOrder()
    }

    @Test
    fun `sensitive server configuration and delivery data are absent from overview requests`() = runTest {
        val session = Native(setOf("cron.list")) { method, params ->
            assertThat(method).isEqualTo("cron.list")
            assertThat(params.toString()).isEqualTo("""{"compact":true,"lastRunStatus":"error","limit":30,"offset":0}""")
            """{"jobs":[{"name":"Backups","lastRunStatus":"error","lastRunError":"Timed out","payload":{"private":"hidden"}}]}"""
        }
        val rows = GatewayReport.Automations.read(session).rows
        assertThat(rows.single().detail).isEqualTo("error · Timed out")
    }

    private class Native(override val methods: Set<String>, val reply: (String, JsonObject) -> String) : AssistantOperatorSession {
        override suspend fun request(method: String, parameters: JsonObject) = Json.parseToJsonElement(reply(method, parameters))
    }
}

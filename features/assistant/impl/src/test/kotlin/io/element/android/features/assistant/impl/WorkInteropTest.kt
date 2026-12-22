// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.assistant.api.JobStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class WorkInteropTest {
    @Test
    fun gatewayFixtureUsesOnlyTheActiveQueryAndSeparatesChildren() {
        val raw = checkNotNull(javaClass.getResourceAsStream("/work-synthetic.json")).bufferedReader().use { it.readText() }
        val frames = Json.parseToJsonElement(raw).jsonArray.map { it.jsonObject }
        val store = WorkWindow("!room:example.org")
        val request = Json.parseToJsonElement(store.request("a".repeat(32))).jsonObject
        fun frame(index: Int) = JsonObject(frames[index] + ("query_id" to request.getValue("query_id")))
        assertThat(request).isEqualTo(frame(0))
        store.receive(frames[1])
        assertThat(store.state.value.available).isFalse()
        store.receive(frame(1))
        assertThat(store.state.value.jobs.count { it.active }).isEqualTo(2)
        store.receive(frame(2))
        val joined = store.state.value.jobs
        assertThat(joined.single { it.status == JobStatus.JOINED }.event).isEqualTo("\$second")
        assertThat(workOrder(joined, WorkTab.Active).map { it.id }).containsExactly("1".repeat(32), "3".repeat(32)).inOrder()
        store.receive(frame(3))
        val latest = store.state.value.jobs
        assertThat(workOrder(latest, WorkTab.Active).single().id).isEqualTo("3".repeat(32))
        assertThat(workOrder(latest, WorkTab.Planned).single().next).isEqualTo(1800000000000L)
        assertThat(workOrder(latest, WorkTab.Ended).single().title).isEqualTo("Programm testen")
        assertThat(workOrder(latest, WorkTab.Input)).isEmpty()
    }
}

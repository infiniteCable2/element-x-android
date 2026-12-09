// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.libraries.matrix.api.device.EncryptedDeviceChannel
import io.element.android.libraries.matrix.api.device.EncryptedDeviceMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantAvatarViewportTest {
    private class Channel : EncryptedDeviceChannel {
        override val isActive = true
        override val messages = MutableSharedFlow<EncryptedDeviceMessage>()
        val sent = mutableListOf<JsonObject>()
        override suspend fun awaitReady() = Unit
        override suspend fun send(eventType: String, contentJson: String): Result<Unit> {
            sent += Json.parseToJsonElement(contentJson).jsonObject.getValue("viewport").jsonObject
            return Result.success(Unit)
        }
        suspend fun deliver(type: String, extra: String = "", room: String = "room", id: String = "session") {
            messages.emit(EncryptedDeviceMessage("io.openclaw.conversation.media", """
                {"version":1,"room_id":"$room","talk_session_id":"$id","direction":"output","medium":"avatar","type":"$type"$extra}
            """.trimIndent()))
        }
    }

    @Test
    fun `waits for layout then coalesces rotation and hides immediately`() = runTest {
        val channel = Channel()
        AssistantAvatarViewport(backgroundScope, channel, "room", "peer", false).use { viewport ->
            channel.deliver("viewport-offer-v1")
            runCurrent()
            assertThat(channel.sent).isEmpty()
            viewport.layout(720, 1280)
            advanceTimeBy(151)
            viewport.layout(800, 640)
            viewport.layout(1280, 720)
            advanceTimeBy(151)
            assertThat(channel.sent.map { it["width"].toString() }).containsExactly("720", "1280").inOrder()
            viewport.hide()
            runCurrent()
            assertThat(channel.sent.last().keys).containsExactly("type", "generation", "available")
            assertThat(channel.sent.last()["available"].toString()).isEqualTo("false")
        }
    }

    @Test
    fun `retains first dot size ignores foreign replies and accepts capped acknowledgement`() = runTest {
        val channel = Channel()
        AssistantAvatarViewport(backgroundScope, channel, "room", "peer", true).use { viewport ->
            viewport.layout(156, 156)
            channel.deliver("viewport-offer-v1", room = "foreign")
            advanceTimeBy(151)
            assertThat(channel.sent).isEmpty()
            channel.deliver("viewport-offer-v1")
            advanceTimeBy(151)
            assertThat(channel.sent.single()["presentation"].toString()).isEqualTo("\"dot\"")
            channel.deliver("viewport-ack-v1", ""","generation":1,"available":true,"width":96,"height":96""", id = "other")
            advanceTimeBy(4001)
            assertThat(channel.sent.last()["generation"].toString()).isEqualTo("2")
            channel.deliver("viewport-ack-v1", ""","generation":2,"available":true,"width":96,"height":96""")
            advanceTimeBy(6000)
            assertThat(channel.sent).hasSize(2)
        }
    }
}

/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.matrix.impl.rtc

import com.google.common.truth.Truth.assertThat
import io.element.android.features.callnative.api.MatrixRtcApplicationEvents
import io.element.android.tests.testutils.testCoroutineDispatchers
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.matrix.rtc.FfiToDeviceMessageIn
import org.matrix.rtc.FfiToDeviceRecipient
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ShieldState
import org.matrix.rustcomponents.sdk.TaskHandle
import org.matrix.rustcomponents.sdk.ToDeviceMessage
import org.matrix.rustcomponents.sdk.ToDeviceMessageListener
import uniffi.matrix_sdk_ui.TimelineEventShieldStateCode

class SdkToDeviceTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun assistantReceivesStatusBeforeAndAfterMediaSubscriptionAndStopsAtLogout() = runTest {
        val talk = "io.openclaw.conversation.talk"
        val client = mockk<Client>()
        every { client.userId() } returns ALICE
        every { client.deviceId() } returns "PHONE"
        val listeners = mutableMapOf<String, ToDeviceMessageListener>()
        val handles = mutableMapOf<String, TaskHandle>()
        coEvery { client.subscribeToCustomToDeviceMessages(any(), any()) } answers {
            val type = firstArg<List<String>>().single()
            listeners[type] = secondArg()
            mockk<TaskHandle>(relaxed = true).also { handles[type] = it }
        }
        val events = mockk<MatrixRtcApplicationEvents>()
        every { events.toDeviceEventTypes } returns setOf(talk)
        val delivered = mutableListOf<String>()
        every { events.receivedToDevice(any(), true) } answers {
            val content = firstArg<FfiToDeviceMessageIn>().contentJson
            check(content != "bad")
            delivered.add(content)
            Unit
        }
        val session = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val backend = SdkMatrixBackend(client, session, testCoroutineDispatchers(), events)
        runCurrent()
        val message = ToDeviceMessage(
            eventType = talk,
            senderId = ALICE,
            content = "early",
            encryptionInfo = anEncryptionInfo(ALICE, ShieldState.None),
        )
        val listener = listeners.getValue(talk)
        listener.onMessage(message)
        runCurrent()
        assertThat(delivered).containsExactly("early")
        val media = backend.subscribeToDevice(listOf(A_KEY_TYPE), mockk(relaxed = true))
        runCurrent()
        media.cancel()
        runCurrent()
        coVerify(exactly = 1) { handles.getValue(A_KEY_TYPE).cancel() }
        listener.onMessage(message.copy(content = "bad"))
        listener.onMessage(message.copy(content = "after"))
        runCurrent()
        assertThat(delivered).containsExactly("early", "after").inOrder()
        session.cancel()
        runCurrent()
        coVerify(exactly = 1) { handles.getValue(talk).cancel() }
    }

    @Test
    fun `sender confirmation does not imply a fully verified device`() {
        val origin = ToDeviceMessage(
            eventType = A_KEY_TYPE,
            senderId = ALICE,
            content = A_CONTENT,
            encryptionInfo = anEncryptionInfo(ALICE, ShieldState.Grey(TimelineEventShieldStateCode.UNSIGNED_DEVICE)),
        )
        assertThat(origin.toRtcDelivery().event.encryption.senderConfirmed).isTrue()
        assertThat(origin.toRtcDelivery().senderVerified).isFalse()
        assertThat(origin.copy(encryptionInfo = anEncryptionInfo(ALICE, ShieldState.None)).toRtcDelivery().senderVerified).isTrue()
    }

    @Test
    fun `an encrypted message comes from its attested sender, not the claimed one`() {
        val message = ToDeviceMessage(
            eventType = A_KEY_TYPE,
            senderId = "@claimed:example.org",
            content = A_CONTENT,
            encryptionInfo = anEncryptionInfo(ALICE, ShieldState.None),
        ).toFfi()

        assertThat(message.sender).isEqualTo(ALICE)
        assertThat(message.eventType).isEqualTo(A_KEY_TYPE)
        assertThat(message.contentJson).isEqualTo(A_CONTENT)
        assertThat(message.encryption.encrypted).isTrue()
        assertThat(message.encryption.senderDeviceId).isEqualTo(A_SENDER_DEVICE)
        assertThat(message.encryption.senderConfirmed).isTrue()
    }

    @Test
    fun `a message in the clear says so and keeps its claimed sender`() {
        val message = ToDeviceMessage(eventType = A_KEY_TYPE, senderId = ALICE, content = A_CONTENT, encryptionInfo = null).toFfi()

        assertThat(message.sender).isEqualTo(ALICE)
        assertThat(message.encryption.encrypted).isFalse()
    }

    @Test
    fun `every recipient gets a verdict, failed only where the SDK could not serve it`() {
        val recipients = listOf(
            FfiToDeviceRecipient(ALICE, "A1"),
            FfiToDeviceRecipient(ALICE, "A2"),
            FfiToDeviceRecipient(BOB, "B1"),
        )

        val deliveries = recipients.toDeliveries(mapOf(ALICE to listOf("A2")))

        assertThat(deliveries.map { Triple(it.userId, it.deviceId, it.error != null) }).containsExactly(
            Triple(ALICE, "A1", false),
            Triple(ALICE, "A2", true),
            Triple(BOB, "B1", false),
        ).inOrder()
    }

    private companion object {
        const val A_KEY_TYPE = "io.element.call.encryption_keys"
        const val A_CONTENT = """{"keys":[]}"""
        const val ALICE = "@alice:example.org"
        const val BOB = "@bob:example.org"
    }
}

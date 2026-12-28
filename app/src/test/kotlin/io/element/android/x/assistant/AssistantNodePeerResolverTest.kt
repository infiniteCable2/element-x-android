/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.encryption.EncryptionService
import io.element.android.libraries.matrix.api.encryption.identity.IdentityState
import io.element.android.libraries.matrix.api.room.JoinedRoom
import io.element.android.libraries.matrix.api.room.RoomMember
import io.element.android.libraries.matrix.api.room.RoomMembershipState
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.sessionstorage.api.SessionData
import io.element.android.libraries.sessionstorage.api.SessionStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

class AssistantNodePeerResolverTest {
    private val chat = AssistantChat(SessionId("@sample:example.org"), RoomId("!sample:example.org"), voiceEnabled = true)
    private val selected = MutableStateFlow<AssistantChat?>(chat)
    private val peerId = UserId("@assistant:example.org")
    private var verified: IdentityState? = IdentityState.Verified
    private var encrypted: Boolean? = true
    private var direct = true
    private var count = 2L
    private var memberId = peerId
    private var membership = RoomMembershipState.JOIN
    private var afterIdentity: () -> Unit = {}
    private val lockState = MutableStateFlow<LockScreenLockState>(LockScreenLockState.Unlocked)
    private val mandatorySetup = MutableStateFlow(false)
    private val client = mockk<MatrixClient>()
    private val room = mockk<JoinedRoom>(relaxed = true)
    private val encryption = mockk<EncryptionService>()
    private val sessions = mockk<SessionStore> {
        coEvery { getSession(chat.sessionId.value) } returns mockk<SessionData> { every { isTokenValid } returns true }
    }
    private val resolver = AssistantNodePeerResolver(
        mockk<AppPreferencesStore> { every { getAssistantChatFlow() } returns selected },
        sessions,
        object : LockScreenService {
            override val lockState = this@AssistantNodePeerResolverTest.lockState
            override fun isPinSetup() = MutableStateFlow(true)
            override fun isSetupRequired() = mandatorySetup
        },
        mockk<MatrixClientProvider> { coEvery { getOrRestore(chat.sessionId) } returns Result.success(client) },
        mockk<AssistantDirectory> {
            every { navigation(chat.sessionId) } returns kotlinx.coroutines.flow.flowOf(
                io.element.android.libraries.preferences.api.store.AssistantNavigationState(
                    main = chat.copy(confirmedAssistantUserId = peerId.value, confirmedAssistantDeviceId = "SAMPLEDEVICE"),
                )
            )
        },
    )

    init {
        coEvery { client.getRoom(chat.roomId) } returns room
        every { client.encryptionService } returns encryption
        every { room.info() } answers {
            mockk {
                every { currentUserMembership } returns io.element.android.libraries.matrix.api.room.CurrentUserMembership.JOINED
                every { isDirect } returns direct
                every { isEncrypted } returns encrypted
                every { joinedMembersCount } returns count
            }
        }
        coEvery { room.getDirectRoomMember() } answers {
            RoomMember(
                userId = memberId,
                displayName = null,
                avatarUrl = null,
                membership = membership,
                isNameAmbiguous = false,
                powerLevel = 0,
                isIgnored = false,
                role = RoomMember.Role.User,
                membershipChangeReason = null,
                isServiceMember = false,
                displayedStatus = null,
            )
        }
        // MockK's generic any<UserId>() constructs a random invalid value-class ID while recording the signature.
        coEvery { encryption.getUserIdentity(peerId, fallbackToServer = true) } answers {
            afterIdentity()
            Result.success(verified)
        }
    }

    private suspend fun resolve(device: String = "SAMPLEDEVICE") = resolver.resolve(chat.sessionId.value, chat.roomId.value, device)

    @Test
    fun `only a transport failure during background identity lookup is eligible for retry`() = runTest {
        val offline = IOException("Synthetic network interruption")
        coEvery { encryption.getUserIdentity(peerId, fallbackToServer = true) } returns Result.failure(offline)
        assertThat(resolve()).isNull()
        val result = runCatching { resolver.resolve(chat.sessionId.value, chat.roomId.value, "SAMPLEDEVICE", propagateNetworkFailure = true) }
        assertThat(result.exceptionOrNull()).isSameInstanceAs(offline)

        coEvery { encryption.getUserIdentity(peerId, fallbackToServer = true) } returns Result.success(IdentityState.VerificationViolation)
        assertThat(resolver.resolve(chat.sessionId.value, chat.roomId.value, "SAMPLEDEVICE", propagateNetworkFailure = true)).isNull()
    }

    @Test
    fun `only personally verified direct encrypted joined peer can be selected`() = runTest {
        assertThat(resolve()!!.second.peerUserId).isEqualTo(peerId.value)
        assertThat(resolve()!!.second.peerDeviceId).isEqualTo("SAMPLEDEVICE")
        for (state in listOf(null, IdentityState.Pinned, IdentityState.PinViolation, IdentityState.VerificationViolation)) {
            verified = state
            assertThat(resolve()).isNull()
        }
    }

    @Test
    fun `groups unknown encryption absent peer self and departed peer are rejected`() = runTest {
        direct = false
        assertThat(resolve()).isNull()
        direct = true
        count = 3
        assertThat(resolve()).isNull()
        count = 2
        encrypted = null
        assertThat(resolve()).isNull()
        encrypted = false
        assertThat(resolve()).isNull()
        encrypted = true
        membership = RoomMembershipState.LEAVE
        assertThat(resolve()).isNull()
        membership = RoomMembershipState.JOIN
        memberId = chat.sessionId
        assertThat(resolve()).isNull()
        coEvery { room.getDirectRoomMember() } returns null
        assertThat(resolve()).isNull()
    }

    @Test
    fun `wildcard and invalid device IDs and a missing or different target cannot bind`() = runTest {
        for (device in listOf("*", "", " ", "two devices", "a\nb", "a".repeat(256))) assertThat(resolve(device)).isNull()
        selected.value = chat.copy(roomId = RoomId("!other:example.org"))
        assertThat(resolve()).isNull()
        selected.value = null
        assertThat(resolve()).isNull()
    }

    @Test
    fun `the configured Node can still bind while assistant voice is disabled`() = runTest {
        selected.value = chat.copy(voiceEnabled = false)
        val resolved = checkNotNull(resolve())
        assertThat(resolved.first).isEqualTo(selected.value)
        assertThat(resolved.second.peerDeviceId).isEqualTo("SAMPLEDEVICE")
    }

    @Test
    fun `membership changing during verification cannot authorise the old DM shape`() = runTest {
        afterIdentity = { count = 3 }
        assertThat(resolve()).isNull()
        count = 2
        afterIdentity = { memberId = UserId("@replacement:example.org") }
        assertThat(resolve()).isNull()
    }

    @Test
    fun `PIN lock and target change during identity lookup cannot authorise a stale selection`() = runTest {
        afterIdentity = { lockState.value = LockScreenLockState.Locked }
        assertThat(resolve()).isNull()
        lockState.value = LockScreenLockState.Unlocked
        afterIdentity = { selected.value = null }
        assertThat(resolve()).isNull()
        selected.value = chat
        afterIdentity = {}
        mandatorySetup.value = true
        assertThat(resolve()).isNull()
    }

    @Test
    fun onlyPinnedDirectPeerCanOfferAVerificationHandoff() = runTest {
        val device = io.element.android.libraries.matrix.api.core.DeviceId("MOBILE")
        val target = io.element.android.features.assistant.api.OperatorTarget(chat.sessionId, chat.roomId, peerId, device)
        every { client.sessionId } returns chat.sessionId
        every { client.deviceId } returns device
        client.checkInvitationPeer(target)
        verified = IdentityState.Pinned
        val needed = runCatching { client.checkInvitationPeer(target) }.exceptionOrNull()
        assertThat(needed).isInstanceOf(io.element.android.features.assistant.impl.InvitationVerificationRequired::class.java)
        assertThat(client.verifiedAssistantPeer(chat.sessionId, chat.roomId)).isNull()
        suspend fun denied() {
            assertThat(runCatching { client.checkInvitationPeer(target) }.exceptionOrNull()?.javaClass).isEqualTo(IllegalStateException::class.java)
        }
        count = 3
        denied()
        count = 2
        encrypted = false
        denied()
        encrypted = true
        for (state in listOf(null, IdentityState.PinViolation, IdentityState.VerificationViolation)) {
            verified = state
            denied()
        }
        verified = IdentityState.Pinned
        afterIdentity = { membership = RoomMembershipState.LEAVE }
        denied()
    }

    @Test
    fun enrollmentKeepsReviewedChatWhenThePreferredDirectRoomChanges() = runTest {
        val device = io.element.android.libraries.matrix.api.core.DeviceId("GATEWAY")
        val alternate = RoomId("!other:example.org")
        every { client.sessionId } returns chat.sessionId
        every { client.deviceId } returns io.element.android.libraries.matrix.api.core.DeviceId("PHONE")
        coEvery { client.findDM(peerId) } returns Result.success(alternate)
        coEvery { client.getRoom(alternate) } returns null
        val links = DefaultVerifiedOperatorLinks(
            preferences = mockk(),
            directory = mockk(),
            capability = mockk(),
            sessions = sessions,
            lockScreen = object : LockScreenService {
                override val lockState = this@AssistantNodePeerResolverTest.lockState
                override fun isPinSetup() = MutableStateFlow(true)
                override fun isSetupRequired() = mandatorySetup
            },
            clients = mockk<MatrixClientProvider> { coEvery { getOrRestore(chat.sessionId) } returns Result.success(client) },
            channels = mockk(),
            identities = mockk(),
            credentials = mockk(),
        )
        suspend fun offer(bound: RoomId?) = links.enrollment(chat.sessionId, peerId, device, bound)
        verified = IdentityState.Pinned
        val required = runCatching { offer(chat.roomId) }.exceptionOrNull()
        assertThat(required).isInstanceOf(io.element.android.features.assistant.impl.InvitationVerificationRequired::class.java)
        assertThat((required as io.element.android.features.assistant.impl.InvitationVerificationRequired).target.room).isEqualTo(chat.roomId)
        verified = IdentityState.Verified
        offer(chat.roomId)
        io.mockk.coVerify(exactly = 0) { client.findDM(peerId) }
        assertThat(runCatching { offer(null) }.isFailure).isTrue()
        io.mockk.coVerify(exactly = 1) { client.findDM(peerId) }
        coEvery { client.findDM(peerId) } returns Result.success(chat.roomId)
        offer(null)
        suspend fun denied() {
            assertThat(runCatching { offer(chat.roomId) }.exceptionOrNull()?.javaClass).isEqualTo(IllegalStateException::class.java)
        }
        assertThat(runCatching { offer(alternate) }.isFailure).isTrue()
        encrypted = false
        denied()
        encrypted = true
        direct = false
        denied()
        direct = true
        count = 3
        denied()
        count = 2
        memberId = UserId("@other:example.org")
        coEvery { encryption.getUserIdentity(memberId, fallbackToServer = true) } returns Result.success(IdentityState.Verified)
        denied()
        assertThat(client.verifiedAssistantPeer(chat.sessionId, chat.roomId, peerId)).isNull()
        io.mockk.coVerify(exactly = 0) { encryption.getUserIdentity(memberId, fallbackToServer = true) }
        memberId = peerId
        verified = IdentityState.VerificationViolation
        denied()
        verified = IdentityState.Verified
        lockState.value = LockScreenLockState.Locked
        denied()
    }
}

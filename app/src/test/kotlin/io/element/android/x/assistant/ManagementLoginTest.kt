// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import com.google.common.truth.Truth.assertThat
import io.element.android.features.lockscreen.api.LockScreenLockState
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantNavigationState
import io.element.android.libraries.sessionstorage.api.LoginType
import io.element.android.libraries.sessionstorage.api.SessionData
import io.element.android.libraries.sessionstorage.api.SessionStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.Date

class ManagementLoginTest {
    private val account = SessionId("@owner:example.org")
    private val login = SessionData(
        userId = account.value, deviceId = "PHONE", accessToken = "synthetic", refreshToken = null,
        homeserverUrl = "https://example.org", oAuthData = null, loginTimestamp = Date(1L),
        isTokenValid = true, loginType = LoginType.PASSWORD, passphrase = null, sessionPath = "", cachePath = "",
        position = 0, lastUsageIndex = 1, userDisplayName = null, userAvatarUrl = null, userAvatarData = null,
    )
    private val member = login.copy(userId = "@member:example.org", lastUsageIndex = 2)
    private val logins = MutableStateFlow(listOf(login))
    private val chat = AssistantChat(
        account, RoomId("!main:example.org"), confirmedAssistantUserId = "@nova:example.org", confirmedAssistantDeviceId = "PEER",
    )
    private val navigation = MutableStateFlow(AssistantNavigationState(visible = true, main = chat))
    private val directory = mockk<AssistantDirectory> { every { navigation(account) } returns this@ManagementLoginTest.navigation }
    private val sessions = mockk<SessionStore> {
        every { sessionsFlow() } returns logins
        coEvery { getLatestSession() } answers { logins.value.firstOrNull() }
        coEvery { getSession(account.value) } answers { logins.value.singleOrNull { it.userId == account.value } }
    }
    private val screen = object : LockScreenService {
        override val lockState = MutableStateFlow<LockScreenLockState>(LockScreenLockState.Unlocked)
        override fun isPinSetup() = MutableStateFlow(true)
        override fun isSetupRequired() = MutableStateFlow(false)
    }
    private val clients = mockk<MatrixClientProvider>()
    private val links = DefaultVerifiedOperatorLinks(
        preferences = mockk(), directory = directory, capability = mockk(), sessions = sessions, lockScreen = screen,
        clients = clients, channels = mockk(), identities = mockk(), credentials = mockk(),
    )
    private val matrix = DefaultMatrixAccounts(sessions, screen, directory)

    @Test
    fun invitationHintTracksOnlyTheCurrentMatrixLogin() = runTest {
        val needed = MutableStateFlow(true)
        val client = mockk<MatrixClient> {
            every { sessionId } returns account
            every { deviceId } returns DeviceId(login.deviceId)
            every { sessionVerificationService.needsSessionVerification } returns needed
        }
        every { clients.getOrNull(account) } returns client
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { links.needsInvitationSessionVerification(account).collect { seen.add(it) } }
        testScheduler.runCurrent()
        assertThat(seen).containsExactly(true)
        needed.value = false
        testScheduler.runCurrent()
        needed.value = true
        testScheduler.runCurrent()
        logins.value = listOf(login.copy(accessToken = "replacement"))
        testScheduler.runCurrent()
        needed.value = false
        testScheduler.runCurrent()
        needed.value = true
        testScheduler.runCurrent()
        assertThat(seen).containsExactly(true, false, true, false).inOrder()
    }

    @Test
    fun invitationHintIgnoresAnotherDeviceOrBackgroundAccount() = runTest {
        val client = mockk<MatrixClient> {
            every { sessionId } returns account
            every { deviceId } returns DeviceId("OTHER")
        }
        every { clients.getOrNull(account) } returns client
        links.needsInvitationSessionVerification(account).collect { error("Unexpected hint") }
        logins.value = listOf(member, login)
        links.needsInvitationSessionVerification(account).collect { error("Background hint") }
        io.mockk.coVerify(exactly = 0) { clients.getOrRestore(any()) }
    }

    @Test
    fun backgroundLoginAndDisabledAssistantCannotOpenManagement() = runTest {
        assertThat(links.managementTarget(account)).isNotNull()
        logins.value = listOf(member, login)
        assertThat(links.managementTarget(account)).isNull()
        assertThat(links.currentTarget(account)).isNotNull()
        logins.value = listOf(login)
        navigation.value = navigation.value.copy(visible = false)
        assertThat(links.managementTarget(account)).isNull()
        navigation.value = navigation.value.copy(visible = true)
        assertThat(links.managementTarget(account)).isNotNull()
        logins.value = listOf(login.copy(accessToken = ""))
        assertThat(links.managementTarget(account)).isNull()
        logins.value = listOf(login.copy(deviceId = ""))
        assertThat(links.managementTarget(account)).isNull()
    }

    @Test
    fun switchingLoginDuringTargetLookupDiscardsTheOldResult() = runTest {
        coEvery { sessions.getLatestSession() } returnsMany listOf(login, member)
        assertThat(links.managementTarget(account)).isNull()
    }

    @Test
    fun bothAreasInvalidateOnReplacementButIgnoreProfileUpdates() = runTest {
        var openClawChecks = 0
        var matrixChecks = 0
        backgroundScope.launch { links.managementChanges(account).collect { openClawChecks++ } }
        backgroundScope.launch { matrix.changes(account).collect { matrixChecks++ } }
        fun expect(count: Int) {
            testScheduler.runCurrent()
            assertThat(openClawChecks).isEqualTo(count)
            assertThat(matrixChecks).isEqualTo(count)
        }
        expect(1)
        logins.value = listOf(login.copy(userDisplayName = "Owner", userAvatarData = "synthetic"))
        expect(1)
        logins.value = listOf(login.copy(accessToken = "replacement"))
        expect(2)
        logins.value = listOf(logins.value.first().copy(loginTimestamp = Date(2L)))
        expect(3)
        logins.value = listOf(member, logins.value.first())
        expect(4)
        logins.value = listOf(member.copy(userDisplayName = "Member"), logins.value.last())
        expect(4)
        logins.value = listOf(login)
        expect(5)
        logins.value = listOf(login.copy(isTokenValid = false))
        expect(6)
    }
}

/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.assistant.impl

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.api.OperatorTarget
import io.element.android.libraries.matrix.api.core.DeviceId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "de-w360dp-h640dp")
class InvitationScreenTest : RobolectricTest() {
    private val id = "90f34501-6daf-4ea6-81b8-703fa99ed302"
    private val code = "$id @assistant:test GATEWAY"
    private val account = UserId("@me:test")
    private val fixture = MatrixOperatorConnectionTest()
    private var room = RoomId("!dm:test")
    private var opened = 0
    private var missing = false
    private var created = 0
    private val roomsRequested = mutableListOf<RoomId?>()
    private var registered: String? = null
    private var needsVerification = false
    private var afterRestart = false
    private var disconnectAt = 0
    private var declined = false
    private var operatorSetup = false
    private var localDevice = DeviceId("MOBILE")
    private val ownVerification = MutableStateFlow(false)
    private val links = object : VerifiedOperatorLinks {
        override suspend fun managementTarget(account: SessionId) = error("No management in enrollment")
        override fun managementChanges(account: SessionId) = error("No management in enrollment")
        override fun needsInvitationSessionVerification(account: SessionId) = ownVerification
        override val invitationReturn = InvitationReturn()
        override suspend fun invitationDevice(account: SessionId) = localDevice
        override suspend fun currentTarget(account: SessionId): OperatorTarget? = error("No assistant selected")
        override suspend fun open(target: OperatorTarget) = error("Personal login forbidden")
        override suspend fun createInvitationChat(account: SessionId, peer: UserId, localDevice: DeviceId): RoomId {
            check(peer.value == "@assistant:test" && account.value == "@me:test")
            check(localDevice == this@InvitationScreenTest.localDevice)
            created++
            return room
        }

        override suspend fun enrollment(account: SessionId, peer: UserId, device: DeviceId, boundRoom: RoomId?): EnrollmentLink {
            roomsRequested.add(boundRoom)
            if (missing) throw InvitationChatMissing()
            if (needsVerification) throw InvitationVerificationRequired(OperatorTarget(account, room, peer, device), localDevice)
            return EnrollmentLink(OperatorTarget(account, room, peer, device), registerChat = { registered = it }) {
                opened++
                if (opened == disconnectAt) error("Disconnected")
                when {
                    declined -> fixture.declinedStep()
                    operatorSetup -> fixture.operatorStep(opened)
                    afterRestart -> fixture.savedPhoneStep()
                    else -> fixture.invitationStep(opened)
                }
            }
        }
    }

    @Test
    fun onlyDisplayAddressesForPendingInvitationsOfTheCurrentGatewayAccount() {
        val target = OperatorTarget(account, room, UserId("@assistant:test"), DeviceId("GATEWAY"))
        val row = EnrollmentRow(id, "member", null, "default", "@new:test", 600010, listOf("operator.read"), null)
        assertThat(InvitationAddress.forPending(row, null, target)).isNull()
        assertThat(InvitationAddress.forPending(row, "secondary", target)).isNull()
        assertThat(InvitationAddress.forPending(row, "default", target)?.encode()).isEqualTo(code)
        val active = row.copy(applicant = EnrollmentRow.Applicant(id, "X", "a".repeat(64)))
        assertThat(InvitationAddress.forPending(active, "default", target)).isNull()
    }

    @Test
    fun ownSessionHintFollowsVerificationWithoutSendingOrLosingInput() = runAndroidComposeUiTest<ComponentActivity> {
        val warning = "Verifiziere zuerst deine eigene Matrix-Sitzung"
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        onAllNodesWithText(warning, substring = true).assertCountEquals(0)
        runOnIdle { ownVerification.value = true }
        onNodeWithText(warning, substring = true).performScrollTo().assertIsDisplayed()
        runOnIdle { ownVerification.value = false }
        onAllNodesWithText(warning, substring = true).assertCountEquals(0)
        onNodeWithText("@assistant:test").performScrollTo().assertIsDisplayed()
        runOnIdle {
            assertThat(roomsRequested).isEmpty()
            assertThat(opened).isEqualTo(0)
        }
    }

    @Test
    fun ownVerificationIsDistinctFromAssistantIdentity() = runAndroidComposeUiTest<ComponentActivity> {
        needsVerification = true
        ownVerification.value = true
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNodeWithText("Verifiziere zuerst deine eigene Matrix-Sitzung", substring = true).performScrollTo().assertIsDisplayed()
        runOnIdle { ownVerification.value = false }
        onNode(hasSetTextAction()).performTextReplacement(code)
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Zum Einzelchat").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle { assertThat(opened).isEqualTo(0) }
    }

    @Test
    fun reviewAndSignBeforeAnyPersonalLogin() = runAndroidComposeUiTest<ComponentActivity> {
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        onNodeWithText("@assistant:test").performScrollTo().assertIsDisplayed()
        onNodeWithText("GATEWAY").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle { assertThat(opened).isEqualTo(0) }
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Lesezugriff (erforderlich)").performScrollTo().assertIsDisplayed()
        onNodeWithText("Rückfragen beantworten").performScrollTo().assertIsDisplayed()
        runOnIdle { assertThat(opened).isEqualTo(1) }
        onNodeWithText("Zugriff anfragen").performScrollTo().performClick()
        onNodeWithText("Freigabe steht aus", substring = true).performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        onNodeWithText("Bestehende Anfrage prüfen").performScrollTo().performClick()
        onNodeWithText("Genehmigt.", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Dieses Telefon verbinden").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Rückfragen beantworten").assertCountEquals(0)
        runOnIdle { assertThat(opened).isEqualTo(3) }
        onNodeWithText("Dieses Telefon verbinden").performScrollTo().performClick()
        onNodeWithText("Persönlicher Zugriff bestätigt.").performScrollTo().assertIsDisplayed()
        runOnIdle {
            assertThat(registered).isNull()
            missing = true
        }
        onNodeWithText("Assistenzchat prüfen und hinzufügen").performScrollTo().performClick()
        onNodeWithText("Dein Zugang ist gespeichert. Der Assistenzchat konnte noch nicht bestätigt werden.", substring = true)
            .performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Dieses Telefon verbinden").assertCountEquals(0)
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle {
            assertThat(registered).isNull()
            assertThat(opened).isEqualTo(7)
            missing = false
        }
        onNodeWithText("Assistenzchat prüfen und hinzufügen").performScrollTo().performClick()
        onNodeWithText(
            "Der Chat wurde hinzugefügt. Falls der Tab fehlt, kannst du ihn in den Einstellungen unter „Assistenz“ einblenden. " +
                "Ein vorhandener Hauptchat bleibt ausgewählt."
        ).performScrollTo().assertIsDisplayed()
        runOnIdle {
            assertThat(registered).isEqualTo("main")
            assertThat(opened).isEqualTo(8)
        }
    }

    @Test
    fun approvedPhoneWaitsForDevicePairingAndPreservesTheExistingAssistant() = runAndroidComposeUiTest<ComponentActivity> {
        operatorSetup = true
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        for (step in listOf("Einladung prüfen", "Zugriff anfragen", "Bestehende Anfrage prüfen", "Dieses Telefon verbinden")) {
            onNodeWithText(step).performScrollTo().performClick()
        }
        onNodeWithText("Vergleiche den Fingerabdruck", substring = true).performScrollTo().assertIsDisplayed()
        runOnIdle { assertThat(opened).isEqualTo(6) }
        onNodeWithText("Nach Freigabe fortfahren").performScrollTo().performClick()
        onNodeWithText("Die Verwaltung erfordert eine eigene Freigabe.", substring = true).performScrollTo().assertIsDisplayed()
        for (step in listOf("Assistenzchat prüfen und hinzufügen", "Zugriff anfragen", "Dieses Telefon verbinden")) {
            onAllNodesWithText(step).assertCountEquals(0)
        }
        runOnIdle {
            assertThat(registered).isNull()
            assertThat(opened).isEqualTo(10)
        }
    }

    @Test
    fun revokedApprovalDuringOfflinePeriodEndsSetupWithoutAnotherLogin() = runAndroidComposeUiTest<ComponentActivity> {
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        for (step in listOf("Einladung prüfen", "Zugriff anfragen", "Bestehende Anfrage prüfen")) {
            onNodeWithText(step).performScrollTo().performClick()
        }
        onNodeWithText("Genehmigt.", substring = true).performScrollTo().assertIsDisplayed()
        runOnIdle { declined = true }
        onNodeWithText("Dieses Telefon verbinden").performScrollTo().performClick()
        onNodeWithText("Freigabe zurückgenommen", substring = true).performScrollTo().assertIsDisplayed()
        for (step in listOf("Dieses Telefon verbinden", "Gespeicherten Zugang prüfen", "Bestehende Anfrage prüfen", "main")) {
            onAllNodesWithText(step).assertCountEquals(0)
        }
        onNodeWithText("Andere Einladung verwenden").performScrollTo().performClick()
        onNode(hasSetTextAction()).performTextReplacement(code.replace(id, "59f34501-6daf-4ea6-81b8-703fa99ed302"))
        onNodeWithText("Einladung prüfen").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle {
            assertThat(opened).isEqualTo(4)
            assertThat(registered).isNull()
        }
    }

    @Test
    fun lostApplicationAndStatusRepliesAllowANewInvitationWithoutRepeatingTheRequest() = runAndroidComposeUiTest<ComponentActivity> {
        disconnectAt = 2
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Zugriff anfragen").performScrollTo().performClick()
        onNodeWithText("Der Antragsstatus ist unklar", substring = true).performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle { disconnectAt = 3 }
        onNodeWithText("Bestehende Anfrage prüfen").performScrollTo().performClick()
        onNodeWithText("Der Antragsstatus ist unklar", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Andere Einladung verwenden").performScrollTo().performClick()
        onAllNodesWithText("Bestehende Anfrage prüfen").assertCountEquals(0)
        onAllNodesWithText("Der Antragsstatus ist unklar", substring = true).assertCountEquals(0)
        onNode(hasSetTextAction()).performTextReplacement(code.replace(id, "59f34501-6daf-4ea6-81b8-703fa99ed302"))
        onNodeWithText("Einladung prüfen").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle {
            assertThat(opened).isEqualTo(3)
            assertThat(registered).isNull()
        }
    }

    @Test
    fun lostStatusReplyPreservesKnownPendingApplication() = runAndroidComposeUiTest<ComponentActivity> {
        disconnectAt = 3
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        for (step in listOf("Einladung prüfen", "Zugriff anfragen", "Bestehende Anfrage prüfen")) {
            onNodeWithText(step).performScrollTo().performClick()
        }
        onNodeWithText("Der Antragsstatus ist unklar", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Bestehende Anfrage prüfen").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Andere Einladung verwenden").assertCountEquals(0)
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle { assertThat(opened).isEqualTo(3) }
    }

    @Test
    fun reconnectChecksStatusAfterNetworkErrorWithoutRepeatingActivation() = runAndroidComposeUiTest<ComponentActivity> {
        disconnectAt = 4
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        for (step in listOf("Einladung prüfen", "Zugriff anfragen", "Bestehende Anfrage prüfen", "Dieses Telefon verbinden")) {
            onNodeWithText(step).performScrollTo().performClick()
        }
        onNodeWithText("Verbindung nicht bestätigt.", substring = true).performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Freigabe zurückgenommen", substring = true).assertCountEquals(0)
        runOnIdle { declined = true }
        onNodeWithText("Bestehende Anfrage prüfen").performScrollTo().performClick()
        onNodeWithText("Freigabe zurückgenommen", substring = true).performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Dieses Telefon verbinden").assertCountEquals(0)
        runOnIdle { assertThat(opened).isEqualTo(5) }
    }

    @Test
    fun interruptedReconnectChecksSavedLoginOnTheSameScreen() = runAndroidComposeUiTest<ComponentActivity> {
        disconnectAt = 7
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        for (step in listOf("Einladung prüfen", "Zugriff anfragen", "Bestehende Anfrage prüfen", "Dieses Telefon verbinden")) {
            onNodeWithText(step).performScrollTo().performClick()
        }
        onNodeWithText("Verbindung nicht bestätigt.", substring = true).performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle { afterRestart = true }
        onNodeWithText("Gespeicherten Zugang prüfen").performScrollTo().performClick()
        onNodeWithText("Persönlicher Zugriff bestätigt.").performScrollTo().assertIsDisplayed()
        runOnIdle {
            assertThat(opened).isEqualTo(8)
            assertThat(registered).isNull()
        }
        onNodeWithText("Assistenzchat prüfen und hinzufügen").performScrollTo().performClick()
        runOnIdle { assertThat(registered).isEqualTo("main") }
    }

    @Test
    fun noAccessClaimWhenThePhoneNeverObtainedTheCredential() = runAndroidComposeUiTest<ComponentActivity> {
        disconnectAt = 6
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        for (step in listOf("Einladung prüfen", "Zugriff anfragen", "Bestehende Anfrage prüfen", "Dieses Telefon verbinden")) {
            onNodeWithText(step).performScrollTo().performClick()
        }
        runOnIdle { afterRestart = true }
        onNodeWithText("Gespeicherten Zugang prüfen").performScrollTo().performClick()
        onNodeWithText("bitte den Inhaber", substring = true).performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Persönlicher Zugriff bestätigt.").assertCountEquals(0)
        onAllNodesWithText("Assistenzchat prüfen und hinzufügen").assertCountEquals(0)
        runOnIdle {
            assertThat(opened).isEqualTo(7)
            assertThat(registered).isNull()
        }
    }

    @Test
    fun restartAfterActivationCanFinishTheChatWithoutAnEnrollmentChallenge() = runAndroidComposeUiTest<ComponentActivity> {
        val visible = mutableStateOf(true)
        setContent { ElementTheme { if (visible.value) InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        for (step in listOf("Einladung prüfen", "Zugriff anfragen", "Bestehende Anfrage prüfen", "Dieses Telefon verbinden")) {
            onNodeWithText(step).performScrollTo().performClick()
        }
        onNodeWithText("Persönlicher Zugriff bestätigt.").performScrollTo().assertIsDisplayed()
        runOnIdle {
            assertThat(opened).isEqualTo(7)
            assertThat(registered).isNull()
            visible.value = false
        }
        onAllNodesWithText("Persönlicher Zugriff bestätigt.").assertCountEquals(0)
        runOnIdle {
            afterRestart = true
            visible.value = true
        }
        onNode(hasSetTextAction()).performTextReplacement(code)
        runOnIdle { assertThat(opened).isEqualTo(7) }
        onNodeWithText("Gespeicherten Zugang prüfen").performScrollTo().performClick()
        onNodeWithText("main").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Dieses Telefon verbinden").assertCountEquals(0)
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle {
            assertThat(opened).isEqualTo(8)
            assertThat(registered).isNull()
        }
        onNodeWithText("Assistenzchat prüfen und hinzufügen").performScrollTo().performClick()
        runOnIdle {
            assertThat(opened).isEqualTo(9)
            assertThat(registered).isEqualTo("main")
        }
    }

    @Test
    fun cannotReplaceTheReviewedRoomOrRedirectToAnotherAccount() = runTest {
        val client = EnrollmentClient(links, account)
        val address = InvitationAddress.read(code)
        assertThat(address.encode()).isEqualTo(code)
        for (invalid in listOf("$code operator.admin", "https://example.org/", code.replace("GATEWAY", "GATE\u202EWAY"))) {
            assertThat(runCatching { InvitationAddress.read(invalid) }.isFailure).isTrue()
        }
        assertThat(runCatching { client.inspect(address.copy(peer = account)) }.isFailure).isTrue()
        val preview = client.inspect(address)
        room = RoomId("!another:test")
        assertThat(runCatching { client.submit(preview) }.isFailure).isTrue()
        assertThat(opened).isEqualTo(1)
    }

    @Test
    fun missingRoomNeedsExplicitConsentAndNoAutomaticRetry() = runAndroidComposeUiTest<ComponentActivity> {
        missing = true
        setContent { ElementTheme { InvitationScreen(account, links, { error("Unexpected navigation") }) {} } }
        onNode(hasSetTextAction()).performTextReplacement(code)
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        runOnIdle { assertThat(created).isEqualTo(0) }
        onNodeWithText("Verschlüsselten Chat erstellen").performScrollTo().performClick()
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText(room.value).performScrollTo()
        onAllNodesWithText("Verschlüsselten Chat erstellen").assertCountEquals(0)
        runOnIdle {
            assertThat(opened).isEqualTo(0)
            assertThat(created).isEqualTo(1)
        }
    }


    @Test
    fun returnsFromNativeChatToSameAddressWithoutSubmittingOrRecreating() = runAndroidComposeUiTest<ComponentActivity> {
        val visible = mutableStateOf(true)
        var destination: OperatorTarget? = null
        missing = true
        setContent {
            ElementTheme {
                if (visible.value) InvitationScreen(account, links, { destination = it; visible.value = false }) {}
            }
        }
        onNode(hasSetTextAction()).performTextReplacement(code)
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Verschlüsselten Chat erstellen").performScrollTo().performClick()
        runOnIdle {
            assertThat(created).isEqualTo(1)
            missing = false
            needsVerification = true
        }
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Zum Einzelchat").performScrollTo().performClick()
        onAllNodesWithText("Einladung prüfen").assertCountEquals(0)
        runOnIdle {
            assertThat(destination).isEqualTo(OperatorTarget(account, room, UserId("@assistant:test"), DeviceId("GATEWAY")))
            assertThat(opened).isEqualTo(0)
            needsVerification = false
            visible.value = true
        }
        onNodeWithText("Einladung wieder eingesetzt", substring = true).performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle { assertThat(opened).isEqualTo(0) }
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Zugriff anfragen").performScrollTo().assertIsDisplayed()
        runOnIdle {
            assertThat(created).isEqualTo(1)
            assertThat(opened).isEqualTo(1)
        }
    }

    @Test
    fun invitationCannotFollowAChangedRoomOrASecondLogin() = runTest {
        val address = InvitationAddress.read(code)
        val client = EnrollmentClient(links, account)
        val initial = room
        needsVerification = true
        val required = runCatching { client.inspect(address) }.exceptionOrNull() as InvitationVerificationRequired
        room = RoomId("!changed:test")
        assertThat(runCatching { client.forVerification(address, required.target) }.isFailure).isTrue()
        assertThat(EnrollmentClient(links, account).resume()).isNull()
        room = initial
        client.forVerification(address, required.target)
        val next = EnrollmentClient(links, account)
        assertThat(next.resume()?.address).isEqualTo(address)
        assertThat(EnrollmentClient(links, account).resume()).isNull()
        needsVerification = false
        room = RoomId("!changed:test")
        assertThat(runCatching { next.inspect(address) }.isFailure).isTrue()
        assertThat(runCatching { next.status(address) }.isFailure).isTrue()
        assertThat(opened).isEqualTo(0)
    }

    @Test
    fun clearsDraftAfterExpiryOrAccountOrDeviceChange() {
        var clock = 0L
        val returns = InvitationReturn { clock }
        val address = InvitationAddress.read(code)
        val required = InvitationVerificationRequired(OperatorTarget(account, room, address.peer, address.device), localDevice)
        returns.remember(address, required)
        assertThat(returns.take(UserId("@other:test"), localDevice)).isNull()
        assertThat(returns.take(account, localDevice)).isNull()
        returns.remember(address, required)
        assertThat(returns.take(account, DeviceId("SECOND"))).isNull()
        assertThat(returns.take(account, localDevice)).isNull()
        returns.remember(address, required)
        clock = 600_000L
        assertThat(returns.take(account, localDevice)).isNull()
    }

    @Test
    fun enrollmentBindsOnlyTheCreatedOrReviewedRoomForThisInvitation() = runTest {
        val client = EnrollmentClient(links, account)
        val address = InvitationAddress.read(code)
        val alternate = address.copy(id = "b0079961-3223-465a-9454-7f480c037a2b")
        val createdRoom = client.createChat(address)
        needsVerification = true
        val required = runCatching { client.inspect(address) }.exceptionOrNull() as InvitationVerificationRequired
        client.forVerification(address, required.target)
        val next = EnrollmentClient(links, account)
        assertThat(next.resume()?.address).isEqualTo(address)
        needsVerification = false
        val offer = next.inspect(address)
        next.submit(offer)
        needsVerification = true
        assertThat(runCatching { next.inspect(alternate) }.exceptionOrNull()).isInstanceOf(InvitationVerificationRequired::class.java)
        assertThat(roomsRequested).containsExactly(createdRoom, createdRoom, createdRoom, createdRoom, null).inOrder()
        assertThat(created).isEqualTo(1)
        assertThat(opened).isEqualTo(2)
    }

    @Test
    fun leavingWhileTheOwnerChoosesAChatRestoresTheSameRoomWithoutAnySend() = runAndroidComposeUiTest<ComponentActivity> {
        val visible = mutableStateOf(true)
        missing = true
        setContent {
            ElementTheme {
                if (visible.value) InvitationScreen(account, links, { error("Unexpected navigation") }) {}
            }
        }
        onNode(hasSetTextAction()).performTextReplacement(code)
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Verschlüsselten Chat erstellen").performScrollTo().performClick()
        onNodeWithText(room.value).performScrollTo().assertIsDisplayed()
        runOnIdle { visible.value = false }
        runOnIdle { visible.value = true }
        onNodeWithText(room.value).performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Verschlüsselten Chat erstellen").assertCountEquals(0)
        onAllNodesWithText("Zugriff anfragen").assertCountEquals(0)
        runOnIdle {
            assertThat(created).isEqualTo(1)
            assertThat(opened).isEqualTo(0)
            assertThat(roomsRequested.size).isEqualTo(1)
            missing = false
        }
        onNodeWithText("Einladung prüfen").performScrollTo().performClick()
        onNodeWithText("Zugriff anfragen").performScrollTo().assertIsDisplayed()
        runOnIdle {
            assertThat(roomsRequested.last()).isEqualTo(room)
            assertThat(created).isEqualTo(1)
            assertThat(opened).isEqualTo(1)
        }
    }

    @Test
    fun pendingChatNeverMovesToAnotherLoginOrSurvivesCorrectionOrSuccessfulReview() = runTest {
        val address = InvitationAddress.read(code)
        val client = EnrollmentClient(links, account)
        client.createChat(address)
        localDevice = DeviceId("NEW")
        assertThat(EnrollmentClient(links, account).resume()).isNull()
        localDevice = DeviceId("MOBILE")
        assertThat(EnrollmentClient(links, account).resume()).isNull()
        client.createChat(address)
        client.forgetWaiting()
        assertThat(EnrollmentClient(links, account).resume()).isNull()
        client.createChat(address)
        client.inspect(address)
        assertThat(EnrollmentClient(links, account).resume()).isNull()
    }

    @Test
    fun olderScreenCannotClearTheNewerPendingRoomAndExpiredDraftDoesNotResume() {
        var clock = 0L
        val returns = InvitationReturn { clock }
        val address = InvitationAddress.read(code)
        val target = OperatorTarget(account, room, address.peer, address.device)
        val earlier = returns.waiting(address, target, localDevice)
        val newer = returns.waiting(address, target.copy(room = RoomId("!two:test")), localDevice)
        returns.forget(earlier)
        assertThat(returns.take(account, localDevice)).isSameInstanceAs(newer)
        assertThat(returns.take(account, localDevice)).isNull()
        returns.waiting(address, target, localDevice)
        clock = 600_000L
        assertThat(returns.take(account, localDevice)).isNull()
    }
}

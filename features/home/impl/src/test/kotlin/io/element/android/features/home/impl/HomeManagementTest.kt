/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.home.impl

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import io.element.android.compound.theme.ElementTheme
import io.element.android.features.assistant.impl.ManagementHome
import io.element.android.features.assistant.impl.ManagementSection
import io.element.android.libraries.preferences.api.store.AssistantNavigationState
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "de-w320dp-h640dp")
class HomeManagementTest : RobolectricTest() {
    @Test
    fun returnToManagementRequiresFreshAccessAndRespectsLaterChoices() = runAndroidComposeUiTest<ComponentActivity> {
        val offer = setOf(ManagementSection.Requests)
        val sections = mutableStateOf<Set<ManagementSection>?>(offer)
        val requested = mutableStateOf(HomeNavigationBarItem.Management)
        var shown: HomeState? = null
        setContent {
            val state = aHomeState(currentHomeNavigationBarItem = requested.value) { event ->
                if (event is HomeEvent.SelectHomeNavigationBarItem) requested.value = event.item
            }
            val checked = state.checkedForManagement(sections.value)
            androidx.compose.runtime.SideEffect { shown = checked }
        }
        fun expect(item: HomeNavigationBarItem) = runOnIdle {
            assertThat(checkNotNull(shown).currentHomeNavigationBarItem).isEqualTo(item)
            assertThat(checkNotNull(shown).managementVisible).isEqualTo(!sections.value.isNullOrEmpty())
            assertThat(checkNotNull(shown).checkingManagement).isEqualTo(sections.value == null)
        }
        expect(HomeNavigationBarItem.Management)
        runOnIdle { sections.value = null }
        expect(HomeNavigationBarItem.Management)
        runOnIdle { sections.value = offer }
        expect(HomeNavigationBarItem.Management)
        for (choice in listOf(HomeNavigationBarItem.Chats, HomeNavigationBarItem.Assistants, HomeNavigationBarItem.Spaces)) {
            runOnIdle {
                requested.value = HomeNavigationBarItem.Management
                sections.value = null
            }
            expect(HomeNavigationBarItem.Management)
            runOnIdle { checkNotNull(shown).eventSink(HomeEvent.SelectHomeNavigationBarItem(choice)) }
            runOnIdle { sections.value = offer }
            expect(choice)
        }
        runOnIdle {
            requested.value = HomeNavigationBarItem.Management
            sections.value = emptySet()
        }
        expect(HomeNavigationBarItem.Chats)
        runOnIdle { sections.value = offer }
        expect(HomeNavigationBarItem.Chats)
    }

    @Test
    fun disablingAssistanceDropsSelectionAndIgnoresPreviousPermissions() = runAndroidComposeUiTest<ComponentActivity> {
        val enabled = mutableStateOf(true)
        val offer = setOf(ManagementSection.People)
        val sections = mutableStateOf<Set<ManagementSection>?>(offer)
        val requested = mutableStateOf(HomeNavigationBarItem.Management)
        var shown: HomeState? = null
        setContent {
            val state = aHomeState(currentHomeNavigationBarItem = requested.value) { event ->
                if (event is HomeEvent.SelectHomeNavigationBarItem) requested.value = event.item
            }.copy(assistantEnabled = enabled.value)
            val checked = state.checkedForManagement(sections.value)
            androidx.compose.runtime.SideEffect { shown = checked }
        }
        runOnIdle {
            assertThat(checkNotNull(shown).managementVisible).isTrue()
            enabled.value = false
        }
        runOnIdle {
            assertThat(checkNotNull(shown).managementSections).isEmpty()
            assertThat(requested.value).isEqualTo(HomeNavigationBarItem.Chats)
            sections.value = null
            enabled.value = true
        }
        runOnIdle {
            assertThat(checkNotNull(shown).managementVisible).isFalse()
            sections.value = offer
        }
        runOnIdle {
            assertThat(checkNotNull(shown).managementVisible).isTrue()
            assertThat(requested.value).isEqualTo(HomeNavigationBarItem.Chats)
        }
    }

    @Test
    fun ordinaryChatsNeverOfferManagementDuringSetupOrAfterRevocation() = runAndroidComposeUiTest<ComponentActivity> {
        val sections = mutableStateOf<Set<ManagementSection>?>(null)
        val matrix = mutableStateOf<Boolean?>(null)
        val enabled = mutableStateOf<Boolean?>(true)
        setContent {
            val state = aHomeState().copy(assistantEnabled = enabled.value).checkedForManagement(sections.value, matrix.value)
            ElementTheme {
                HomeBottomBar(
                    managementVisible = state.managementVisible,
                    assistantVisible = state.assistantVisible,
                    assistantUnreadCount = 0,
                    totalUnreadCount = 0,
                    currentHomeNavigationBarItem = state.currentHomeNavigationBarItem,
                    onItemClick = {},
                    floatingActionButton = {},
                )
            }
        }
        fun noManagement() {
            onNodeWithContentDescription("Chats").assertIsDisplayed()
            onNodeWithContentDescription("Verwaltung").assertDoesNotExist()
        }
        noManagement()
        runOnIdle {
            sections.value = setOf(ManagementSection.Key)
            matrix.value = false
        }
        noManagement()
        runOnIdle { sections.value = setOf(ManagementSection.Requests) }
        onNodeWithContentDescription("Verwaltung").assertIsDisplayed()
        runOnIdle { sections.value = emptySet() }
        noManagement()
        runOnIdle { matrix.value = true }
        onNodeWithContentDescription("Verwaltung").assertIsDisplayed()
        runOnIdle { enabled.value = false }
        noManagement()
        runOnIdle {
            enabled.value = true
            sections.value = null
            matrix.value = null
        }
        noManagement()
    }

    @Test
    fun disablingAssistanceAlsoMasksBothOffersOnACopiedState() {
        val granted = aHomeState().withManagementAccess(setOf(ManagementSection.People), matrix = true)
        assertThat(granted.managementVisible).isTrue()
        for (enabled in listOf(false, null)) {
            val hidden = granted.copy(assistantEnabled = enabled)
            assertThat(hidden.managementSections).isEmpty()
            assertThat(hidden.matrixAccountsVisible).isFalse()
            assertThat(hidden.managementVisible).isFalse()
        }
    }

    @Test
    fun restoredTabNeedsAssistanceAndAtLeastOneConfirmedArea() = runAndroidComposeUiTest<ComponentActivity> {
        val enabled = mutableStateOf<Boolean?>(null)
        val gateway = mutableStateOf<Set<ManagementSection>?>(null)
        val matrix = mutableStateOf<Boolean?>(null)
        setContent {
            val state = aHomeState(currentHomeNavigationBarItem = HomeNavigationBarItem.Management)
                .copy(assistantEnabled = enabled.value)
                .checkedForManagement(gateway.value, matrix.value)
            ElementTheme {
                HomeBottomBar(
                    managementVisible = state.managementVisible,
                    assistantVisible = state.assistantVisible,
                    assistantUnreadCount = 0,
                    totalUnreadCount = 0,
                    currentHomeNavigationBarItem = state.currentHomeNavigationBarItem,
                    onItemClick = {},
                    floatingActionButton = {},
                )
            }
        }
        val onlySetup = setOf(ManagementSection.Key)
        val confirmed = setOf(ManagementSection.Gateway)
        for (assistance in listOf(null, false, true)) {
            for (areas in listOf(null, emptySet(), onlySetup, confirmed)) {
                for (accounts in listOf(null, false, true)) {
                    runOnIdle {
                        enabled.value = assistance
                        gateway.value = areas
                        matrix.value = accounts
                    }
                    val tab = onNodeWithContentDescription("Verwaltung")
                    if (assistance == true && (areas == confirmed || accounts == true)) {
                        tab.assertIsDisplayed()
                    } else {
                        tab.assertDoesNotExist()
                    }
                }
            }
        }
        // A new login must not inherit the previous tab while its preference is loading.
        runOnIdle { enabled.value = null }
        onNodeWithContentDescription("Verwaltung").assertDoesNotExist()
        runOnIdle { enabled.value = false }
        onNodeWithContentDescription("Verwaltung").assertDoesNotExist()
    }

    @Test
    fun restoredPresenterWaitsForAssistantPreferenceBeforeDroppingManagement() = runAndroidComposeUiTest<ComponentActivity> {
        val navigation = MutableStateFlow(AssistantNavigationState(visible = true))
        val presenter = TestScope().createHomePresenter(navigation = navigation)
        val active = mutableStateOf(true)
        val history = mutableListOf<HomeState>()
        setContent {
            val saved = rememberSaveableStateHolder()
            if (active.value) {
                saved.SaveableStateProvider("home") {
                    val state = presenter.present().checkedForManagement(setOf(ManagementSection.People))
                    androidx.compose.runtime.SideEffect { history.add(state) }
                }
            }
        }
        runOnIdle { history.last().eventSink(HomeEvent.SelectHomeNavigationBarItem(HomeNavigationBarItem.Management)) }
        for (enabled in listOf(true, false)) {
            runOnIdle {
                assertThat(history.last().managementVisible).isTrue()
                assertThat(history.last().currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Management)
                active.value = false
            }
            runOnIdle {
                history.clear()
                navigation.value = AssistantNavigationState(visible = enabled)
                active.value = true
            }
            runOnIdle {
                assertThat(history.first().checkingManagement).isTrue()
                assertThat(history.first().managementVisible).isFalse()
                assertThat(history.last().checkingManagement).isFalse()
                assertThat(history.last().managementVisible).isEqualTo(enabled)
                if (enabled) {
                    assertThat(history.map { it.currentHomeNavigationBarItem }.distinct()).containsExactly(HomeNavigationBarItem.Management)
                } else {
                    assertThat(history.last().currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Chats)
                }
            }
        }
    }

    @Test
    fun resumingManagementDoesNotFlashChatsOrIgnoreExplicitChatSelection() = runAndroidComposeUiTest<ComponentActivity> {
        val requested = mutableStateOf(HomeNavigationBarItem.Management)
        val offer = setOf(ManagementSection.People)
        val sections = mutableStateOf<Set<ManagementSection>?>(offer)
        val accounts = mutableStateOf<Boolean?>(false)
        val enabled = mutableStateOf<Boolean?>(null)
        var matrixOpened = 0
        setContent {
            val state = aHomeState(currentHomeNavigationBarItem = requested.value) { event ->
                if (event is HomeEvent.SelectHomeNavigationBarItem) requested.value = event.item
            }
            ElementTheme {
                HomeView(
                    homeState = state.copy(assistantEnabled = enabled.value).checkedForManagement(sections.value, accounts.value),
                    onAccounts = { matrixOpened++ },
                    onManage = { error("Unexpected OpenClaw action") },
                    onRoomClick = { _, _ -> },
                    onSettingsClick = {},
                    onAddAccountClick = {},
                    onSwitchToAccount = {},
                    onSetUpRecoveryClick = {},
                    onConfirmRecoveryKeyClick = {},
                    onStartChatClick = {},
                    onCreateSpaceClick = {},
                    onRoomSettingsClick = {},
                    onReportRoomClick = {},
                    onMenuActionClick = {},
                    onDeclineInviteAndBlockUser = {},
                    acceptDeclineInviteView = {},
                    leaveRoomView = {},
                )
            }
        }
        onNodeWithContentDescription("Assistenz").assertDoesNotExist()
        onNodeWithContentDescription("Verwaltung").assertDoesNotExist()
        onNodeWithText("Chats").assertDoesNotExist()
        runOnIdle {
            assertThat(requested.value).isEqualTo(HomeNavigationBarItem.Management)
            enabled.value = true
        }
        onNodeWithText("Verwaltung").assertIsDisplayed()
        // Losing just the OpenClaw binding must also remove the separate people shortcut.
        val people = "Personen und Agenten"
        val matrix = "Matrix-Server · Benutzerkonten"
        runOnIdle { accounts.value = true }
        onNodeWithText("OpenClaw").assertIsDisplayed()
        onNodeWithText(people).assertIsDisplayed()
        onNodeWithContentDescription("Personen verwalten").assertIsDisplayed()
        for (access in listOf(null, setOf(ManagementSection.Key), emptySet())) {
            runOnIdle { sections.value = access }
            onNodeWithContentDescription("Verwaltung").assertIsDisplayed()
            onNodeWithText("OpenClaw").assertDoesNotExist()
            onNodeWithText(people).assertDoesNotExist()
            onNodeWithText("Verwaltungsschlüssel").assertDoesNotExist()
            onNodeWithContentDescription("Personen verwalten").assertDoesNotExist()
            onNodeWithText(matrix).assertIsDisplayed()
        }
        onNodeWithText(matrix).performClick()
        runOnIdle {
            assertThat(matrixOpened).isEqualTo(1)
            assertThat(requested.value).isEqualTo(HomeNavigationBarItem.Management)
            sections.value = offer
        }
        onNodeWithText(people).assertIsDisplayed()
        runOnIdle { accounts.value = false }
        onNodeWithText(matrix).assertDoesNotExist()
        onNodeWithText(people).assertIsDisplayed()
        onNodeWithContentDescription("Personen verwalten").assertIsDisplayed()
        runOnIdle { sections.value = null }
        onNodeWithContentDescription("Verwaltung").assertDoesNotExist()
        onNodeWithText("Verwaltung").assertDoesNotExist()
        onNodeWithContentDescription("Personen verwalten").assertDoesNotExist()
        onNodeWithText("Chats").assertDoesNotExist()
        onNodeWithContentDescription("Chats").assertIsDisplayed().performClick()
        runOnIdle {
            assertThat(requested.value).isEqualTo(HomeNavigationBarItem.Chats)
            sections.value = offer
        }
        onNodeWithText("Chats").assertIsDisplayed()
        onNodeWithContentDescription("Verwaltung").assertIsDisplayed().performClick()
        onNodeWithText("Verwaltung").assertIsDisplayed()
        runOnIdle { sections.value = null }
        onNodeWithText("Chats").assertDoesNotExist()
        runOnIdle {
            accounts.value = null
            sections.value = emptySet()
        }
        onNodeWithText("Chats").assertDoesNotExist()
        onNodeWithContentDescription("Verwaltung").assertDoesNotExist()
        runOnIdle { accounts.value = true }
        onNodeWithText("Matrix-Server · Benutzerkonten").assertIsDisplayed()
        onNodeWithContentDescription("Personen verwalten").assertDoesNotExist()
        runOnIdle {
            accounts.value = false
            sections.value = null
        }
        onNodeWithText("Matrix-Server · Benutzerkonten").assertDoesNotExist()
        onNodeWithText("Chats").assertDoesNotExist()
        runOnIdle { sections.value = emptySet() }
        onNodeWithText("Chats").assertIsDisplayed()
        onNodeWithContentDescription("Verwaltung").assertDoesNotExist()
    }

    @Test
    fun narrowBarKeepsAllDestinationsAndItsSeparateAction() = runAndroidComposeUiTest<ComponentActivity> {
        val visible = mutableStateOf(false)
        val clicks = mutableListOf<HomeNavigationBarItem>()
        var added = false
        setContent {
            ElementTheme {
                Box(Modifier.width(304.dp)) {
                    HomeBottomBar(
                        managementVisible = visible.value,
                        assistantVisible = true,
                        assistantUnreadCount = 0,
                        totalUnreadCount = 0,
                        currentHomeNavigationBarItem = HomeNavigationBarItem.Chats,
                        onItemClick = { clicks.add(it) },
                        floatingActionButton = { HomeFloatingActionButton({ added = true }, R.string.screen_home_manage_people) },
                    )
                }
            }
        }
        onNodeWithContentDescription("Verwaltung").assertDoesNotExist()
        runOnIdle { visible.value = true }
        val labels = listOf("Chats", "Assistenz", "Verwaltung", "Spaces", "Personen verwalten")
        val positions = labels.map { label ->
            val item = onNodeWithContentDescription(label).assertIsDisplayed()
            item.performClick()
            item.fetchSemanticsNode().boundsInRoot
        }
        runOnIdle {
            assertThat(positions.zipWithNext().all { (left, right) -> left.right <= right.left }).isTrue()
            assertThat(clicks).isEqualTo(HomeNavigationBarItem.navigationOrder)
            assertThat(added).isTrue()
            visible.value = false
        }
        onNodeWithContentDescription("Verwaltung").assertDoesNotExist()
    }

    @Test
    fun serversNeverGrantEachOtherAccess() = runAndroidComposeUiTest<ComponentActivity> {
        val matrix = mutableStateOf<Boolean?>(null)
        val claw = mutableStateOf<Set<ManagementSection>?>(null)
        val enabled = mutableStateOf(true)
        var shown: HomeState? = null
        var opened = 0
        setContent {
            val current = aHomeState(currentHomeNavigationBarItem = HomeNavigationBarItem.Management)
                .copy(assistantEnabled = enabled.value).checkedForManagement(claw.value, matrix.value)
            androidx.compose.runtime.SideEffect { shown = current }
            if (current.managementVisible) {
                ElementTheme {
                    ManagementHome(
                        rememberLazyListState(),
                        current.managementSections,
                        openAccounts = if (current.matrixAccountsVisible) ({ opened++ }) else null,
                        open = { error("Unexpected OpenClaw action") },
                    )
                }
            }
        }
        val accounts = "Matrix-Server · Benutzerkonten"
        runOnIdle {
            assertThat(checkNotNull(shown).managementVisible).isFalse()
            matrix.value = true
        }
        onNodeWithText(accounts).assertIsDisplayed().performClick()
        onNodeWithText("Verwaltungsschlüssel").assertDoesNotExist()
        runOnIdle {
            assertThat(opened).isEqualTo(1)
            assertThat(checkNotNull(shown).managementSections).isEmpty()
            claw.value = setOf(ManagementSection.Key)
        }
        onNodeWithText("OpenClaw").assertDoesNotExist()
        onNodeWithText("Verwaltungsschlüssel").assertDoesNotExist()
        onNodeWithText(accounts).assertIsDisplayed()
        runOnIdle { claw.value = setOf(ManagementSection.Key, ManagementSection.Requests) }
        onNodeWithText("OpenClaw").assertIsDisplayed()
        onNodeWithText(accounts).assertIsDisplayed()
        runOnIdle { matrix.value = false }
        onNodeWithText(accounts).assertDoesNotExist()
        onNodeWithText("Verwaltungsschlüssel").assertIsDisplayed()
        runOnIdle {
            claw.value = setOf(ManagementSection.Key)
        }
        onNodeWithText("Verwaltungsschlüssel").assertDoesNotExist()
        runOnIdle {
            assertThat(checkNotNull(shown).managementVisible).isFalse()
            assertThat(checkNotNull(shown).currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Chats)
            enabled.value = false
            matrix.value = true
            claw.value = setOf(ManagementSection.People)
        }
        runOnIdle {
            assertThat(checkNotNull(shown).managementVisible).isFalse()
            assertThat(checkNotNull(shown).matrixAccountsVisible).isFalse()
        }
    }

    @Test
    fun matrixAccessMustMatchThisLoginAndNeverIncludeAccountDataInTheHint() {
        val user = "@reader:example.org"
        val proof = """{"user":"@reader:example.org","device":"A","accounts_read":true,"remaining_ms":8000}"""
        fun decode(json: String, listing: Boolean = false) =
            io.element.android.features.assistant.impl.decodeAccounts(json, user, "A", listing, 9L)
        assertThat(decode(proof).validUntil).isEqualTo(8009L)
        val row = """{"id":"@sample:example.org","locked":true,"suspended":false,"deactivated":false}"""
        val listing = proof.dropLast(1) + ""","accounts":[$row],"more":false}"""
        assertThat(decode(listing, true).accounts.single().locked).isTrue()
        listOf(
            proof.replace("reader", "other"), proof.replace("A", "B"), proof.replace("true", "false"),
            proof.replace("8000", "0"), proof.replace("true", "\"true\""), listing,
        ).forEach { assertThat(runCatching { decode(it) }.isFailure).isTrue() }
        listOf(
            listing.replace("sample:example", "sample:another"), listing.replace(row, "$row,$row"),
            listing.replace("locked", "extra"), listing.replace("more\":false", "more\":true"),
        ).forEach { assertThat(runCatching { decode(it, true) }.isFailure).isTrue() }
    }

    @Test
    fun managementHomeOpensOnlyTheChosenSection() = runAndroidComposeUiTest<ComponentActivity> {
        val sections = mutableListOf<ManagementSection>()
        val available = mutableStateOf(ManagementSection.entries.toSet())
        setContent {
            ElementTheme {
                ManagementHome(rememberLazyListState(), available.value) { sections.add(it) }
            }
        }
        listOf("Anmeldeanfragen", "Personen und Agenten", "Persönliche Gerätezugänge", "Gateway-Status", "Gateway-Einstellungen", "Verwaltungsschlüssel").forEachIndexed { index, text ->
            onNode(hasScrollToIndexAction()).performScrollToIndex(index)
            onNodeWithText(text).assertIsDisplayed().performClick()
        }
        runOnIdle {
            assertThat(sections).isEqualTo(ManagementSection.entries)
            available.value = setOf(ManagementSection.Key)
        }
        onNodeWithText("Gateway-Status").assertDoesNotExist()
        onNodeWithText("Gateway-Einstellungen").assertDoesNotExist()
        onNodeWithText("Anmeldeanfragen").assertDoesNotExist()
        onNodeWithText("Verwaltungsschlüssel").assertIsDisplayed()
    }
}

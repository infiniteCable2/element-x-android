/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

@file:OptIn(ExperimentalCoroutinesApi::class)

package io.element.android.features.home.impl

import com.google.common.truth.Truth.assertThat
import io.element.android.features.announcement.api.Announcement
import io.element.android.features.announcement.api.AnnouncementService
import io.element.android.features.announcement.test.FakeAnnouncementService
import io.element.android.features.home.impl.model.aRoomListRoomSummary
import io.element.android.features.home.impl.roomlist.RoomListContentState
import io.element.android.features.home.impl.roomlist.RoomListState
import io.element.android.features.home.impl.roomlist.aRoomsContentState
import io.element.android.features.home.impl.roomlist.aRoomListState
import io.element.android.features.home.impl.spaces.HomeSpacesState
import io.element.android.features.home.impl.spaces.aHomeSpacesState
import io.element.android.features.rageshake.api.RageshakeFeatureAvailability
import io.element.android.libraries.architecture.Presenter
import io.element.android.libraries.designsystem.utils.snackbar.SnackbarDispatcher
import io.element.android.libraries.featureflag.api.FeatureFlagService
import io.element.android.libraries.featureflag.api.FeatureFlags
import io.element.android.libraries.featureflag.test.FakeFeatureFlagService
import io.element.android.libraries.indicator.api.IndicatorService
import io.element.android.libraries.indicator.test.FakeIndicatorService
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.sync.SyncService
import io.element.android.libraries.matrix.api.user.MatrixUser
import io.element.android.libraries.matrix.test.AN_AVATAR_URL
import io.element.android.libraries.matrix.test.AN_EXCEPTION
import io.element.android.libraries.matrix.test.A_USER_ID
import io.element.android.libraries.matrix.test.A_USER_NAME
import io.element.android.libraries.matrix.test.FakeMatrixClient
import io.element.android.libraries.matrix.test.sync.FakeSyncService
import io.element.android.libraries.sessionstorage.api.SessionStore
import io.element.android.libraries.sessionstorage.test.InMemorySessionStore
import io.element.android.libraries.sessionstorage.test.aSessionData
import io.element.android.tests.testutils.WarmUpRule
import io.element.android.tests.testutils.lambda.lambdaRecorder
import io.element.android.tests.testutils.lambda.value
import io.element.android.tests.testutils.test
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.test.room.aRoomSummary
import io.element.android.libraries.matrix.test.roomlist.FakeDynamicRoomList
import io.element.android.libraries.matrix.test.roomlist.FakeRoomListService
import io.element.android.libraries.preferences.api.store.AssistantChat
import io.element.android.libraries.preferences.api.store.AssistantNavigation
import io.element.android.libraries.preferences.api.store.AssistantNavigationState
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

class HomePresenterTest {
    @get:Rule
    val warmUpRule = WarmUpRule()

    @Test
    fun `present - should start with no user and then load user with success`() = runTest {
        val matrixClient = FakeMatrixClient(
            userDisplayName = null,
            userAvatarUrl = null,
        )
        matrixClient.givenGetProfileResult(matrixClient.sessionId, Result.success(MatrixUser(matrixClient.sessionId, A_USER_NAME, AN_AVATAR_URL)))
        val presenter = createHomePresenter(
            client = matrixClient,
            rageshakeFeatureAvailability = { flowOf(false) },
            sessionStore = InMemorySessionStore(
                initialList = listOf(
                    aSessionData(
                        sessionId = matrixClient.sessionId.value,
                        userDisplayName = null,
                        userAvatarUrl = null,
                    )
                ),
            ),
        )
        presenter.test {
            val initialState = awaitItem()
            assertThat(initialState.currentUserAndNeighbors.first()).isEqualTo(
                MatrixUser(A_USER_ID, null, null)
            )
            assertThat(initialState.canReportBug).isFalse()
            skipItems(1)
            val withUserState = awaitItem()
            assertThat(withUserState.currentUserAndNeighbors.first()).isEqualTo(
                MatrixUser(A_USER_ID, A_USER_NAME, AN_AVATAR_URL)
            )
            assertThat(withUserState.showAvatarIndicator).isFalse()
        }
    }

    @Test
    fun `a room opened from the dot returns to the visible assistant tab only for a known assistant`() = runTest {
        val client = FakeMatrixClient()
        val room = RoomId("!assistant:example.org")
        val chat = AssistantChat(client.sessionId, room, confirmedAssistantUserId = "@assistant:example.org", confirmedAssistantDeviceId = "BOT")
        val navigation = MutableStateFlow(AssistantNavigationState(visible = true, main = chat, chats = mapOf(room to chat)))
        val requests = Channel<RoomId>(Channel.CONFLATED)
        val openings = requests.receiveAsFlow()
        val presenter = createHomePresenter(client = client, navigation = navigation)
        requests.trySend(room)
        Presenter { presenter.present(openings) }.test {
            runCurrent()
            val opened = expectMostRecentItem()
            assertThat(opened.currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Assistants)
            opened.eventSink(HomeEvent.SelectHomeNavigationBarItem(HomeNavigationBarItem.Chats))
            runCurrent()
            assertThat(expectMostRecentItem().currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Chats)
            requests.trySend(RoomId("!friend:example.org"))
            runCurrent()
            expectNoEvents()
            navigation.value = navigation.value.copy(visible = false)
            runCurrent()
            assertThat(expectMostRecentItem().assistantVisible).isFalse()
            requests.trySend(room)
            runCurrent()
            expectNoEvents()
        }
    }

    @Test
    fun `turning the assistant tab off restores confirmed DMs to Chats and keeps personal conversations visible`() = runTest {
        val nova = RoomId("!nova:example.org")
        val friend = RoomId("!friend:example.org")
        val allRooms = FakeDynamicRoomList()
        val client = FakeMatrixClient(roomListService = FakeRoomListService(allRooms = allRooms))
        val chat = AssistantChat(client.sessionId, nova, confirmedAssistantUserId = "@nova:example.org", confirmedAssistantDeviceId = "NOVA")
        val navigation = MutableStateFlow(AssistantNavigationState(visible = true, main = chat, chats = mapOf(nova to chat)))
        allRooms.summaries.value = listOf(
            aRoomSummary(roomId = nova, isEncrypted = true, isDirect = true, joinedMembersCount = 2L, numUnreadNotifications = 2),
            aRoomSummary(roomId = friend),
        )
        val list = aRoomListState(contentState = aRoomsContentState(summaries = persistentListOf(
            aRoomListRoomSummary(id = nova.value), aRoomListRoomSummary(id = friend.value),
        )))
        createHomePresenter(client = client, navigation = navigation, roomListPresenter = Presenter { list }).test {
            runCurrent()
            val active = expectMostRecentItem()
            fun HomeState.roomIds() = (roomListState.contentState as RoomListContentState.Rooms).summaries.map { it.roomId }
            assertThat(active.roomIds()).containsExactly(friend)
            assertThat(active.assistantUnreadCount).isEqualTo(2)
            active.eventSink(HomeEvent.SelectHomeNavigationBarItem(HomeNavigationBarItem.Assistants))
            runCurrent()
            assertThat(expectMostRecentItem().currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Assistants)
            navigation.value = navigation.value.copy(visible = false)
            runCurrent()
            val hidden = expectMostRecentItem()
            assertThat(hidden.currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Chats)
            assertThat(hidden.roomIds()).containsExactly(nova, friend).inOrder()
        }
    }

    @Test
    fun `present - can report bug`() = runTest {
        val presenter = createHomePresenter(
            rageshakeFeatureAvailability = { flowOf(true) },
            sessionStore = InMemorySessionStore(
                updateUserProfileResult = { _, _, _, _ -> },
            ),
        )
        presenter.test {
            val initialState = awaitItem()
            assertThat(initialState.canReportBug).isFalse()
            val finalState = awaitItem()
            assertThat(finalState.canReportBug).isTrue()
        }
    }

    @Test
    fun `present - show avatar indicator`() = runTest {
        val indicatorService = FakeIndicatorService()
        val presenter = createHomePresenter(
            indicatorService = indicatorService,
            sessionStore = InMemorySessionStore(
                updateUserProfileResult = { _, _, _, _ -> },
            ),
        )
        presenter.test {
            val initialState = awaitItem()
            assertThat(initialState.showAvatarIndicator).isFalse()
            assertThat(initialState.showAppUpdateIndicator).isFalse()
            indicatorService.setShowRoomListTopBarIndicator(true)
            val finalState = awaitItem()
            assertThat(finalState.showAvatarIndicator).isTrue()
            indicatorService.setShowAppUpdateIndicator(true)
            assertThat(awaitItem().showAppUpdateIndicator).isTrue()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `present - total unread count is updated with the totalUnreadCountFlow`() = runTest {
        val syncService = FakeSyncService()
        val client = FakeMatrixClient(syncService = syncService)
        val presenter = createHomePresenter(
            client = client,
            syncService = syncService,
        )
        presenter.test {
            assertThat(awaitItem().totalUnreadCount).isEqualTo(0)
            client.givenTotalUnreadCount(5)
            advanceTimeBy(200.milliseconds)
            assertThat(awaitItem().totalUnreadCount).isEqualTo(5)
        }
    }

    @Test
    fun `present - should start with no user and then load user with error`() = runTest {
        val matrixClient = FakeMatrixClient(
            userDisplayName = null,
            userAvatarUrl = null,
        )
        matrixClient.givenGetProfileResult(matrixClient.sessionId, Result.failure(AN_EXCEPTION))
        val presenter = createHomePresenter(
            client = matrixClient,
            sessionStore = InMemorySessionStore(
                updateUserProfileResult = { _, _, _, _ -> },
            ),
        )
        presenter.test {
            val initialState = awaitItem()
            assertThat(initialState.currentUserAndNeighbors.first()).isEqualTo(MatrixUser(matrixClient.sessionId))
            // No new state is coming
        }
    }

    @Test
    fun `present - NavigationBar change`() = runTest {
        val presenter = createHomePresenter(
            sessionStore = InMemorySessionStore(
                updateUserProfileResult = { _, _, _, _ -> },
            ),
        )
        presenter.test {
            val initialState = awaitItem()
            with(HomeNavigationBarItem) {
                assertThat(from(2)).isEqualTo(HomeNavigationBarItem.Assistants)
                assertThat(visibleItems(true, true)).isEqualTo(navigationOrder)
                assertThat(visibleItems(true, false)).isEqualTo(listOf(HomeNavigationBarItem.Chats, HomeNavigationBarItem.Assistants, HomeNavigationBarItem.Spaces))
                assertThat(visibleItems(false, true)).isEqualTo(listOf(HomeNavigationBarItem.Chats, HomeNavigationBarItem.Spaces))
                assertThat(visibleItems(false, false)).isEqualTo(listOf(HomeNavigationBarItem.Chats, HomeNavigationBarItem.Spaces))
                val selected = initialState.copy(assistantEnabled = true, currentHomeNavigationBarItem = HomeNavigationBarItem.Management)
                assertThat(selected.withManagementAccess(setOf(io.element.android.features.assistant.impl.ManagementSection.Key)).currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Chats)
                assertThat(selected.withManagementAccess(setOf(io.element.android.features.assistant.impl.ManagementSection.People)).currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Management)
                assertThat(selected.withManagementAccess(emptySet()).currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Chats)
            }
            assertThat(HomeNavigationBarItem.from(1)).isEqualTo(HomeNavigationBarItem.Spaces)
            assertThat(HomeNavigationBarItem.navigationOrder).containsExactly(
                HomeNavigationBarItem.Chats, HomeNavigationBarItem.Assistants, HomeNavigationBarItem.Management, HomeNavigationBarItem.Spaces,
            ).inOrder()
            assertThat(initialState.currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Chats)
            initialState.eventSink(HomeEvent.SelectHomeNavigationBarItem(HomeNavigationBarItem.Spaces))
            val finalState = awaitItem()
            assertThat(finalState.currentHomeNavigationBarItem).isEqualTo(HomeNavigationBarItem.Spaces)
        }
    }

    @Test
    fun `present - multi account announcement is shown when announced, feature enabled and a single account`() = runTest {
        val presenter = createHomePresenter(
            sessionStore = InMemorySessionStore(
                initialList = listOf(aSessionData()),
                updateUserProfileResult = { _, _, _, _ -> },
            ),
            announcementService = FakeAnnouncementService(
                initialAnnouncementsToShowFlowValue = listOf(Announcement.MultiAccount),
            ),
            featureFlagService = FakeFeatureFlagService(
                initialState = mapOf(FeatureFlags.MultiAccount.key to true),
            ),
        )
        presenter.test {
            assertThat(awaitItem().showMultiAccountAnnouncement).isFalse()
            assertThat(expectMostRecentItem().showMultiAccountAnnouncement).isTrue()
        }
    }

    @Test
    fun `present - multi account announcement is not shown when the feature is disabled`() = runTest {
        val presenter = createHomePresenter(
            sessionStore = InMemorySessionStore(
                initialList = listOf(aSessionData()),
                updateUserProfileResult = { _, _, _, _ -> },
            ),
            announcementService = FakeAnnouncementService(
                initialAnnouncementsToShowFlowValue = listOf(Announcement.MultiAccount),
            ),
            featureFlagService = FakeFeatureFlagService(
                initialState = mapOf(FeatureFlags.MultiAccount.key to false),
            ),
        )
        presenter.test {
            assertThat(expectMostRecentItem().showMultiAccountAnnouncement).isFalse()
        }
    }

    @Test
    fun `present - multi account announcement is not shown and is dismissed when there are several accounts`() = runTest {
        val onAnnouncementDismissedResult = lambdaRecorder<Announcement, Unit> { }
        val presenter = createHomePresenter(
            sessionStore = InMemorySessionStore(
                initialList = listOf(
                    aSessionData(sessionId = "@alice:server.org"),
                    aSessionData(sessionId = "@bob:server.org"),
                ),
                updateUserProfileResult = { _, _, _, _ -> },
            ),
            announcementService = FakeAnnouncementService(
                initialAnnouncementsToShowFlowValue = listOf(Announcement.MultiAccount),
                onAnnouncementDismissedResult = onAnnouncementDismissedResult,
            ),
            featureFlagService = FakeFeatureFlagService(
                initialState = mapOf(FeatureFlags.MultiAccount.key to true),
            ),
        )
        presenter.test {
            assertThat(expectMostRecentItem().showMultiAccountAnnouncement).isFalse()
            onAnnouncementDismissedResult.assertions().isCalledOnce()
                .with(value(Announcement.MultiAccount))
        }
    }

    @Test
    fun `present - dismiss multi account announcement`() = runTest {
        val onAnnouncementDismissedResult = lambdaRecorder<Announcement, Unit> { }
        val announcementService = FakeAnnouncementService(
            initialAnnouncementsToShowFlowValue = listOf(Announcement.MultiAccount),
            onAnnouncementDismissedResult = onAnnouncementDismissedResult,
        )
        val presenter = createHomePresenter(
            sessionStore = InMemorySessionStore(
                initialList = listOf(aSessionData()),
                updateUserProfileResult = { _, _, _, _ -> },
            ),
            announcementService = announcementService,
            featureFlagService = FakeFeatureFlagService(
                initialState = mapOf(FeatureFlags.MultiAccount.key to true),
            ),
        )
        presenter.test {
            val state = expectMostRecentItem()
            assertThat(state.showMultiAccountAnnouncement).isTrue()
            state.eventSink(HomeEvent.DismissMultiAccountAnnouncement)
            announcementService.emitAnnouncementsToShow(emptyList())
            assertThat(awaitItem().showMultiAccountAnnouncement).isFalse()
            onAnnouncementDismissedResult.assertions().isCalledOnce()
                .with(value(Announcement.MultiAccount))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `present - dismissing the swipe avatar announcement`() = runTest {
        val onAnnouncementDismissedResult = lambdaRecorder<Announcement, Unit> { }
        val presenter = createHomePresenter(
            announcementService = FakeAnnouncementService(
                onAnnouncementDismissedResult = onAnnouncementDismissedResult,
            ),
            appCoroutineScope = this,
        )
        presenter.test {
            val state = expectMostRecentItem()
            state.eventSink(HomeEvent.DismissSwipeAvatarAnnouncement)
            runCurrent()
            onAnnouncementDismissedResult.assertions().isCalledOnce()
                .with(value(Announcement.SwipeAvatarToSwitchAccount))
        }
    }

    @Test
    fun `present - total unread count is loaded in the initial state`() = runTest {
        val client = FakeMatrixClient()
        val presenter = createHomePresenter(client = client)

        assertThat(client.totalUnreadCount()).isEqualTo(Result.success(0L))

        client.givenTotalUnreadCount(5)

        presenter.test {
            assertThat(awaitItem().totalUnreadCount).isEqualTo(5)
        }
    }
}

internal fun TestScope.createHomePresenter(
    client: MatrixClient = FakeMatrixClient(),
    syncService: SyncService = FakeSyncService(),
    snackbarDispatcher: SnackbarDispatcher = SnackbarDispatcher(),
    rageshakeFeatureAvailability: RageshakeFeatureAvailability = RageshakeFeatureAvailability { flowOf(false) },
    indicatorService: IndicatorService = FakeIndicatorService(),
    homeSpacesPresenter: Presenter<HomeSpacesState> = Presenter { aHomeSpacesState() },
    sessionStore: SessionStore = InMemorySessionStore(),
    announcementService: AnnouncementService = FakeAnnouncementService(),
    featureFlagService: FeatureFlagService = FakeFeatureFlagService(),
    appCoroutineScope: CoroutineScope = backgroundScope,
    navigation: MutableStateFlow<AssistantNavigationState> = MutableStateFlow(AssistantNavigationState()),
    roomListPresenter: Presenter<RoomListState> = Presenter { aRoomListState() },
) = HomePresenter(
    client = client,
    assistants = object : AssistantNavigation {
        override fun navigation(account: SessionId) = navigation
        override suspend fun setVisible(account: SessionId, visible: Boolean) { navigation.value = navigation.value.copy(visible = visible) }
    },
    syncService = syncService,
    snackbarDispatcher = snackbarDispatcher,
    indicatorService = indicatorService,
    roomListPresenter = roomListPresenter,
    homeSpacesPresenter = homeSpacesPresenter,
    rageshakeFeatureAvailability = rageshakeFeatureAvailability,
    sessionStore = sessionStore,
    announcementService = announcementService,
    featureFlagService = featureFlagService,
    appCoroutineScope = appCoroutineScope,
)

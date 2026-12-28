/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2023-2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.login.impl.screens.loginpassword

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import com.google.common.truth.Truth.assertThat
import io.element.android.features.login.impl.accountprovider.AccountProviderDataSource
import io.element.android.features.login.impl.accountprovider.SaveAccountProviderToHistory
import io.element.android.features.login.impl.accountprovider.anAccountProviderDataSource
import io.element.android.libraries.architecture.AsyncData
import io.element.android.libraries.matrix.api.accountprovider.matrixOrgAccountProvider
import io.element.android.libraries.matrix.api.auth.OneTimeLogin
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.test.AN_EXCEPTION
import io.element.android.libraries.matrix.test.A_PASSWORD
import io.element.android.libraries.matrix.test.A_SESSION_ID
import io.element.android.libraries.matrix.test.A_USER_NAME
import io.element.android.libraries.matrix.test.A_USER_NAME_2
import io.element.android.libraries.matrix.test.auth.FakeMatrixAuthenticationService
import io.element.android.libraries.matrix.test.auth.aMatrixHomeServerDetails
import io.element.android.libraries.preferences.api.store.AppPreferencesStore
import io.element.android.libraries.preferences.test.InMemoryAppPreferencesStore
import io.element.android.libraries.qrcode.MatrixLoginCode
import io.element.android.tests.testutils.WarmUpRule
import io.element.android.tests.testutils.test
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

class LoginPasswordPresenterTest {
    @Test
    fun onlyAConfirmedMatchingScanCanSubmitTheCodeOnce() = runTest {
        val auth = FakeMatrixAuthenticationService()
        val user = "@family:matrix.org"
        val token = "synthetic-token-for-tests"
        val data = MatrixLoginCode.encode(user, token).encodeToByteArray()
        val credential = checkNotNull(MatrixLoginCode.scan(data, "matrix.org", "family"))
        assertThat(MatrixLoginCode.scan(data, "other.org", "")).isNull()
        assertThat(MatrixLoginCode.scan(data, "matrix.org", "someone")).isNull()
        assertThat(MatrixLoginCode.scan(data + 10.toByte(), "matrix.org", "")).isNull()
        assertThat(MatrixLoginCode.scan("matrix:device".encodeToByteArray(), "matrix.org", "")).isNull()
        assertThat(MatrixLoginCode.scan(ByteArray(541), "matrix.org", "")).isNull()
        assertThat(credential.toString()).doesNotContain(token)
        var attempts = 0
        auth.firstLogin = OneTimeLogin("matrix.org") { target, code ->
            assertThat(target).isEqualTo(user)
            assertThat(code).isEqualTo(token)
            attempts++
            Result.success(A_SESSION_ID)
        }
        createLoginPasswordPresenter(authenticationService = auth).test {
            val scan = LoginPasswordEvent.ConfirmScan(credential)
            val initial = awaitItem()
            initial.eventSink(scan)
            initial.eventSink(LoginPasswordEvent.ToggleFirstLogin)
            val chosen = awaitItem()
            chosen.login.setTextAndPlaceCursorAtEnd("other")
            chosen.eventSink(scan)
            assertThat(attempts).isEqualTo(0)
            chosen.login.setTextAndPlaceCursorAtEnd("family")
            chosen.eventSink(scan)
            chosen.eventSink(scan)
            assertThat(chosen.password.text.toString()).isEmpty()
            assertThat(awaitItem().loginAction).isInstanceOf(AsyncData.Loading::class.java)
            assertThat(awaitItem().loginAction).isEqualTo(AsyncData.Success(A_SESSION_ID))
            assertThat(attempts).isEqualTo(1)
        }
    }

    @Test
    fun firstLoginDoesNotReusePasswordsOrResubmitCodes() = runTest {
        val auth = FakeMatrixAuthenticationService()
        var attempts = 0
        auth.firstLogin = OneTimeLogin("matrix.org") { user, code ->
            assertThat(user).isEqualTo("member")
            assertThat(code).isEqualTo("example")
            attempts++
            Result.success(A_SESSION_ID)
        }
        createLoginPasswordPresenter(authenticationService = auth).test {
            val initial = awaitItem()
            assertThat(initial.offerFirstLogin).isTrue()
            initial.password.setTextAndPlaceCursorAtEnd(A_PASSWORD)
            initial.eventSink(LoginPasswordEvent.ToggleFirstLogin)
            val chosen = awaitItem()
            assertThat(chosen.useFirstLogin).isTrue()
            assertThat(chosen.password.text.toString()).isEmpty()
            chosen.login.setTextAndPlaceCursorAtEnd("member")
            chosen.password.setTextAndPlaceCursorAtEnd("example")
            chosen.eventSink(LoginPasswordEvent.Submit)
            chosen.eventSink(LoginPasswordEvent.Submit)
            assertThat(chosen.password.text.toString()).isEmpty()
            assertThat(awaitItem().loginAction).isInstanceOf(AsyncData.Loading::class.java)
            assertThat(awaitItem().loginAction).isEqualTo(AsyncData.Success(A_SESSION_ID))
            assertThat(attempts).isEqualTo(1)
        }
    }

    @Test
    fun lostOfferNeverFallsBackToPasswordLogin() = runTest {
        val auth = FakeMatrixAuthenticationService()
        auth.firstLogin = OneTimeLogin("matrix.org") { _, _ -> error("Not expected") }
        createLoginPasswordPresenter(authenticationService = auth).test {
            awaitItem().eventSink(LoginPasswordEvent.ToggleFirstLogin)
            val selected = awaitItem()
            selected.login.setTextAndPlaceCursorAtEnd("member")
            selected.password.setTextAndPlaceCursorAtEnd("example")
            auth.firstLogin = null
            selected.eventSink(LoginPasswordEvent.Submit)
            assertThat(awaitItem().loginAction).isInstanceOf(AsyncData.Loading::class.java)
            assertThat(awaitItem().loginAction).isInstanceOf(AsyncData.Failure::class.java)
            assertThat(selected.password.text.toString()).isEmpty()
        }
    }

    @Test
    fun scanUsesBoundServerNameEvenWhenTheClientApiHasAPort() = runTest {
        val auth = FakeMatrixAuthenticationService()
        val user = "@family:matrix.example.org"
        val token = "synthetic-token-for-tests"
        val data = MatrixLoginCode.encode(user, token).encodeToByteArray()
        val providers = anAccountProviderDataSource()
        providers.setUrl("https://matrix.example.org:8448")
        var count = 0
        auth.firstLogin = OneTimeLogin("matrix.example.org") { target, code ->
            assertThat(target).isEqualTo(user)
            assertThat(code).isEqualTo(token)
            count++
            Result.success(A_SESSION_ID)
        }
        createLoginPasswordPresenter(authenticationService = auth, accountProviderDataSource = providers).test {
            awaitItem().eventSink(LoginPasswordEvent.ToggleFirstLogin)
            val chosen = awaitItem()
            assertThat(chosen.accountProvider.friendlyServerName()).isEqualTo("matrix.example.org:8448")
            val server = checkNotNull(chosen.firstLoginServer)
            assertThat(server).isEqualTo("matrix.example.org")
            val wrong = MatrixLoginCode.encode("$user:8448", token).encodeToByteArray()
            assertThat(MatrixLoginCode.scan(wrong, server, "")).isNull()
            val credential = checkNotNull(MatrixLoginCode.scan(data, server, ""))
            chosen.eventSink(LoginPasswordEvent.ConfirmScan(credential))
            assertThat(awaitItem().loginAction).isInstanceOf(AsyncData.Loading::class.java)
            assertThat(awaitItem().loginAction).isEqualTo(AsyncData.Success(A_SESSION_ID))
            assertThat(count).isEqualTo(1)
        }
    }

    @Test
    fun changedAccountNamespaceCancelsAnAlreadyScannedCode() = runTest {
        val auth = FakeMatrixAuthenticationService()
        auth.firstLogin = OneTimeLogin("matrix.org") { _, _ -> error("Stale offer") }
        val data = MatrixLoginCode.encode("@family:matrix.org", "synthetic-token-for-tests").encodeToByteArray()
        createLoginPasswordPresenter(authenticationService = auth).test {
            awaitItem().eventSink(LoginPasswordEvent.ToggleFirstLogin)
            val chosen = awaitItem()
            val credential = checkNotNull(MatrixLoginCode.scan(data, checkNotNull(chosen.firstLoginServer), ""))
            auth.firstLogin = OneTimeLogin("other.org") { _, _ -> error("Wrong account namespace") }
            chosen.eventSink(LoginPasswordEvent.ConfirmScan(credential))
            assertThat(awaitItem().loginAction).isInstanceOf(AsyncData.Loading::class.java)
            assertThat(awaitItem().loginAction).isInstanceOf(AsyncData.Failure::class.java)
        }
    }

    @get:Rule
    val warmUpRule = WarmUpRule()

    @Test
    fun `present - initial state`() = runTest {
        createLoginPasswordPresenter().test {
            val initialState = awaitItem()
            assertThat(initialState.accountProvider).isEqualTo(matrixOrgAccountProvider)
            assertThat(initialState.login.text.toString()).isEmpty()
            assertThat(initialState.password.text.toString()).isEmpty()
            assertThat(initialState.loginAction).isEqualTo(AsyncData.Uninitialized)
            assertThat(initialState.submitEnabled).isFalse()
        }
    }

    @Test
    fun `present - initial login is in the first state and can be modified`() = runTest {
        createLoginPasswordPresenter(
            initialLogin = A_USER_NAME,
        ).test {
            val initialState = awaitItem()
            assertThat(initialState.login.text.toString()).isEqualTo(A_USER_NAME)
            // Login can be changed
            initialState.login.setTextAndPlaceCursorAtEnd(A_USER_NAME_2)
            assertThat(initialState.login.text.toString()).isEqualTo(A_USER_NAME_2)
        }
    }

    @Test
    fun `present - enter login and password`() = runTest {
        val authenticationService = FakeMatrixAuthenticationService(
            setHomeserverResult = {
                Result.success(aMatrixHomeServerDetails())
            },
        )
        createLoginPasswordPresenter(
            authenticationService = authenticationService,
        ).test {
            val initialState = awaitItem()
            initialState.login.setTextAndPlaceCursorAtEnd(A_USER_NAME)
            assertThat(initialState.login.text.toString()).isEqualTo(A_USER_NAME)
            assertThat(initialState.password.text.toString()).isEmpty()
            assertThat(initialState.submitEnabled).isFalse()
            initialState.password.setTextAndPlaceCursorAtEnd(A_PASSWORD)
            assertThat(initialState.password.text.toString()).isEqualTo(A_PASSWORD)
            assertThat(initialState.submitEnabled).isTrue()
        }
    }

    @Test
    fun `present - submit`() = runTest {
        val authenticationService = FakeMatrixAuthenticationService(
            setHomeserverResult = {
                Result.success(aMatrixHomeServerDetails())
            },
        )
        createLoginPasswordPresenter(
            authenticationService = authenticationService,
        ).test {
            val initialState = awaitItem()
            initialState.login.setTextAndPlaceCursorAtEnd(A_USER_NAME)
            initialState.password.setTextAndPlaceCursorAtEnd(A_PASSWORD)
            val loginAndPasswordState = initialState
            loginAndPasswordState.eventSink.invoke(LoginPasswordEvent.Submit)
            val submitState = awaitItem()
            assertThat(submitState.loginAction).isInstanceOf(AsyncData.Loading::class.java)
            val loggedInState = awaitItem()
            assertThat(loggedInState.loginAction).isEqualTo(AsyncData.Success(A_SESSION_ID))
        }
    }

    @Test
    fun `present - successful login saves the account provider to history`() = runTest {
        val authenticationService = FakeMatrixAuthenticationService(
            setHomeserverResult = {
                Result.success(aMatrixHomeServerDetails())
            },
        )
        val appPreferencesStore = InMemoryAppPreferencesStore()
        createLoginPasswordPresenter(
            authenticationService = authenticationService,
            appPreferencesStore = appPreferencesStore,
        ).test {
            val initialState = awaitItem()
            initialState.login.setTextAndPlaceCursorAtEnd(A_USER_NAME)
            initialState.password.setTextAndPlaceCursorAtEnd(A_PASSWORD)
            val loginAndPasswordState = initialState
            loginAndPasswordState.eventSink.invoke(LoginPasswordEvent.Submit)
            skipItems(1)
            val loggedInState = awaitItem()
            assertThat(loggedInState.loginAction).isEqualTo(AsyncData.Success(A_SESSION_ID))
            assertThat(appPreferencesStore.getHomeserverHistoryFlow().first())
                .containsExactly(matrixOrgAccountProvider.serverName)
        }
    }

    @Test
    fun `present - submit with error`() = runTest {
        val authenticationService = FakeMatrixAuthenticationService(
            setHomeserverResult = {
                Result.success(aMatrixHomeServerDetails())
            },
        )
        createLoginPasswordPresenter(
            authenticationService = authenticationService,
        ).test {
            val initialState = awaitItem()
            initialState.login.setTextAndPlaceCursorAtEnd(A_USER_NAME)
            initialState.password.setTextAndPlaceCursorAtEnd(A_PASSWORD)
            val loginAndPasswordState = initialState
            authenticationService.givenLoginError(AN_EXCEPTION)
            loginAndPasswordState.eventSink.invoke(LoginPasswordEvent.Submit)
            val submitState = awaitItem()
            assertThat(submitState.loginAction).isInstanceOf(AsyncData.Loading::class.java)
            val loggedInState = awaitItem()
            assertThat(loggedInState.loginAction).isEqualTo(AsyncData.Failure<SessionId>(AN_EXCEPTION))
        }
    }

    @Test
    fun `present - clear error`() = runTest {
        val authenticationService = FakeMatrixAuthenticationService(
            setHomeserverResult = {
                Result.success(aMatrixHomeServerDetails())
            },
        )
        createLoginPasswordPresenter(
            authenticationService = authenticationService,
        ).test {
            val initialState = awaitItem()
            initialState.login.setTextAndPlaceCursorAtEnd(A_USER_NAME)
            initialState.password.setTextAndPlaceCursorAtEnd(A_PASSWORD)
            val loginAndPasswordState = initialState
            authenticationService.givenLoginError(AN_EXCEPTION)
            loginAndPasswordState.eventSink.invoke(LoginPasswordEvent.Submit)
            val submitState = awaitItem()
            assertThat(submitState.loginAction).isInstanceOf(AsyncData.Loading::class.java)
            val loggedInState = awaitItem()
            // Check an error was returned
            assertThat(loggedInState.loginAction).isEqualTo(AsyncData.Failure<SessionId>(AN_EXCEPTION))
            // Assert the error is then cleared
            loggedInState.eventSink(LoginPasswordEvent.ClearError)
            val clearedState = awaitItem()
            assertThat(clearedState.loginAction).isEqualTo(AsyncData.Uninitialized)
        }
    }

    private fun createLoginPasswordPresenter(
        initialLogin: String = "",
        authenticationService: FakeMatrixAuthenticationService = FakeMatrixAuthenticationService(),
        accountProviderDataSource: AccountProviderDataSource = anAccountProviderDataSource(),
        appPreferencesStore: AppPreferencesStore = InMemoryAppPreferencesStore(),
    ): LoginPasswordPresenter = LoginPasswordPresenter(
        initialLogin = initialLogin,
        authenticationService = authenticationService,
        accountProviderDataSource = accountProviderDataSource,
        saveAccountProviderToHistory = SaveAccountProviderToHistory(accountProviderDataSource, appPreferencesStore),
    )
}

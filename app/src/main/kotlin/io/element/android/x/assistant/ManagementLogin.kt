// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x.assistant

import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.sessionstorage.api.SessionData
import io.element.android.libraries.sessionstorage.api.SessionStore
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun SessionData?.forManagement(account: SessionId): SessionData? = this?.takeIf {
    it.userId == account.value && it.isTokenValid && it.deviceId.isNotBlank() && it.accessToken.isNotBlank()
}

// SessionStore orders sessions by descending usage. A signed-in account in the background is not the active login.
internal fun SessionStore.managementLoginChanges(account: SessionId) = sessionsFlow()
    .map { it.firstOrNull().forManagement(account) }
    .distinctUntilChanged(::sameManagementLogin)
    .map { Unit }

// Profile edits are unrelated to the login. Reusing the device ID alone does not preserve a grant.
internal fun sameManagementLogin(first: SessionData?, second: SessionData?): Boolean {
    if (first == null || second == null) return first == second
    return first.userId == second.userId && first.deviceId == second.deviceId &&
        first.homeserverUrl == second.homeserverUrl && first.accessToken == second.accessToken &&
        first.loginTimestamp == second.loginTimestamp && first.lastUsageIndex == second.lastUsageIndex
}

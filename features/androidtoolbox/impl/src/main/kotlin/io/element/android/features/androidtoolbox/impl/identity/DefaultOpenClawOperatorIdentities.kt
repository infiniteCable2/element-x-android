/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.features.androidtoolbox.impl.identity

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import io.element.android.features.androidtoolbox.api.OpenClawDeviceIdentityStore
import io.element.android.features.androidtoolbox.api.OpenClawOperatorIdentities
import io.element.android.libraries.core.coroutine.CoroutineDispatchers
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

@ContributesBinding(AppScope::class)
class DefaultOpenClawOperatorIdentities(
    private val storage: AndroidNodeCredentialStorage,
    private val dispatchers: CoroutineDispatchers,
) : OpenClawOperatorIdentities {
    override fun forPeer(sessionId: String, roomId: String, userId: String, deviceId: String): OpenClawDeviceIdentityStore {
        val fields = listOf(sessionId, roomId, userId, deviceId)
        require(fields.all(String::isNotBlank))
        val encoded = JsonArray(fields.map(::JsonPrimitive)).toString().toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(encoded).base64Url()
        return StoredDeviceIdentity(storage, dispatchers, "operator.identity.v1.$digest")
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import io.element.android.features.assistant.api.AssistantOperatorAccess
import io.element.android.features.assistant.api.OperatorTarget
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.io.encoding.Base64

internal const val NODE_SETUP = "device.pair.setupNode"
internal fun ByteArray.digestHex() = MessageDigest.getInstance("SHA-256").digest(this).toHexString()
internal fun randomBytes() = ByteArray(32).also { SecureRandom().nextBytes(it) }

internal class SetupEndpoint private constructor(val host: String, val port: Int, val session: String?, val pin: String?) {
    companion object {
        private val address = Regex("""([0-9]{1,3}(?:\.[0-9]{1,3}){3}):([1-9][0-9]{3,4})""")
        private val qr = Regex("openclaw://pair/" + address.pattern + "/([0-9a-f]{32})/([0-9a-f]{64})")

        fun parse(input: String, scanned: Boolean): SetupEndpoint {
            val match = requireNotNull((if (scanned) qr else address).matchEntire(input))
            val host = match.groupValues[1]
            val ip = host.split('.').map { it.toInt().also { n -> require(n in 0..255 && it == n.toString()) } }
            require(ip[0] == 10 || ip[0] == 172 && ip[1] in 16..31 || ip[0] == 192 && ip[1] == 168)
            val port = match.groupValues[2].toInt()
            require(port in 1024..65535)
            return SetupEndpoint(host, port, match.groupValues.getOrNull(3), match.groupValues.getOrNull(4))
        }
    }
}

internal interface SetupLink {
    val pin: String
    suspend fun post(path: String, body: JsonObject): JsonObject
}

private fun JsonObject.stringValue(name: String): String = (getValue(name) as JsonPrimitive).also { require(it.isString) }.content
private fun JsonObject.millis(name: String): Long = requireNotNull((getValue(name) as JsonPrimitive).takeUnless { it.isString }?.longOrNull)
private val encoding = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

internal class SetupPeer(val id: String, val publicKey: String) {
    init {
        require(publicKey.length == 43)
        val raw = encoding.decode(publicKey)
        require(raw.size == 32 && encoding.encode(raw) == publicKey && id == raw.digestHex())
    }
}

internal class SetupGrant(private val payload: JsonObject, peer: SetupPeer) {
    val expires = payload.millis("expiresAtMs")

    init {
        require(payload.keys == setOf("deviceId", "setupCode", "expiresAtMs") && payload.stringValue("deviceId") == peer.id)
        val code = payload.stringValue("setupCode")
        require(code.length in 1..7000)
        val raw = encoding.decode(code)
        require(encoding.encode(raw) == code)
        val setup = Json.parseToJsonElement(raw.decodeToString(throwOnInvalidSequence = true)) as JsonObject
        require(setup.keys == setOf("url", "bootstrapToken") && setup.stringValue("bootstrapToken").isNotBlank())
        val uri = URI(setup.stringValue("url"))
        require(uri.scheme == "wss" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null && uri.query == null)
    }

    fun delivery(session: String): JsonObject = JsonObject(payload + ("session" to JsonPrimitive(session)))
}

internal suspend fun AssistantOperatorAccess.issueSetup(target: OperatorTarget, operator: String, peer: SetupPeer): SetupGrant {
    check(currentTarget(target.account) == target && isPaired(target))
    val grant = withSession(target) { session ->
        check(session.operatorId == operator && NODE_SETUP in session.methods && operator != peer.id)
        val response = session.request(NODE_SETUP, buildJsonObject {
            put("deviceId", peer.id)
            put("publicKey", peer.publicKey)
        })
        SetupGrant(response as JsonObject, peer)
    }
    check(currentTarget(target.account) == target && isPaired(target))
    return grant
}

internal class SetupChallenge(val peer: SetupPeer, val digits: String, val deadline: Long)

internal class NodeSetup(
    private val endpoint: SetupEndpoint,
    private val link: SetupLink,
    private val elapsed: () -> Long,
    private val now: () -> Long = System::currentTimeMillis,
    private val client: ByteArray = randomBytes(),
) {
    private var session: String? = null
    private val used = java.util.concurrent.atomic.AtomicBoolean()
    var requested = false
        private set
    var delivering = false
        private set

    private suspend fun exchange(path: String, body: JsonObject): String {
        val result = link.post(path, body)
        check(result.keys == setOf("session", "state") && result.stringValue("session") == session)
        return result.stringValue("state")
    }

    suspend fun run(
        approve: suspend (SetupChallenge) -> String,
        issue: suspend (SetupPeer) -> SetupGrant,
    ) {
        check(used.compareAndSet(false, true))
        try {
            val start = elapsed()
            val hello = link.post("start", buildJsonObject { put("commit", client.digestHex()) })
            check(hello.keys == setOf("session", "nonce", "deviceId", "publicKey", "remainingMs"))
            val id = hello.stringValue("session")
            require(id.matches(Regex("[a-f0-9]{32}")) && (endpoint.session == null || endpoint.session == id))
            require(endpoint.pin == null || endpoint.pin == link.pin)
            session = id
            val server = hello.stringValue("nonce")
            require(server.matches(Regex("[a-f0-9]{64}")))
            val peer = SetupPeer(hello.stringValue("deviceId"), hello.stringValue("publicKey"))
            val remaining = hello.millis("remainingMs")
            require(remaining in 1..180_000L)
            val deadline = start + remaining
            val nonce = client.toHexString()
            val input = listOf("openclaw-pair", id, link.pin, peer.id, nonce, server).joinToString("|")
            val digits = (input.encodeToByteArray().digestHex().take(16).toULong(16) % 100000000uL).toString().padStart(8, '0')
            val status = buildJsonObject { put("session", id) }
            withTimeout(deadline - elapsed()) {
                check(exchange("reveal", buildJsonObject { put("session", id); put("nonce", nonce) }) == "pending")
                val answer = approve(SetupChallenge(peer, digits, deadline))
                check(MessageDigest.isEqual(answer.encodeToByteArray(), digits.encodeToByteArray()))
                while (true) {
                    check(elapsed() < deadline)
                    when (exchange("status", status)) {
                        "pending" -> delay(1000)
                        "confirmed" -> break
                        else -> error("Invalid setup state")
                    }
                }
                currentCoroutineContext().ensureActive()
                check(elapsed() < deadline)
                requested = true
                val grant = issue(peer)
                currentCoroutineContext().ensureActive()
                check(elapsed() < deadline && grant.expires > now())
                delivering = true
                withTimeout(grant.expires - now()) {
                    check(exchange("finish", grant.delivery(id)) == "accepted")
                }
            }
        } finally {
            client.fill(0)
            val id = session
            if (!delivering && id != null) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(2000) {
                        runCatching { exchange("cancel", buildJsonObject { put("session", id) }) }
                    }
                }
            }
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.features.assistant.impl

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resumeWithException

/** Private to one physical attempt. The manual pin is authenticated later by the on-device comparison. */
internal class SetupTrust(private val endpoint: SetupEndpoint, private val now: () -> Long = System::currentTimeMillis) : X509TrustManager {
    private var observed: String? = endpoint.pin
    val pin: String get() = checkNotNull(observed)

    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException()

    @Synchronized
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        try {
            val cert = requireNotNull(chain?.singleOrNull())
            cert.checkValidity(java.util.Date(now()))
            require(cert.notAfter.time - cert.notBefore.time in 1..210_000L)
            require(cert.basicConstraints == -1 && cert.sigAlgOID == "1.2.840.10045.4.3.2")
            require(cert.subjectX500Principal == cert.issuerX500Principal)
            val curve = (cert.publicKey as ECPublicKey).params
            require(curve.curve.field.fieldSize == 256 && curve.order.toString(16) == "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")
            require(cert.subjectAlternativeNames?.any { it.first() == 7 && it.getOrNull(1) == endpoint.host } == true)
            cert.verify(cert.publicKey)
            val actual = cert.encoded.digestHex()
            require(observed == null || actual == observed)
            observed = actual
        } catch (_: Exception) {
            throw CertificateException("Setup certificate rejected")
        }
    }
}

internal fun onLink(local: Inet4Address, prefix: Int, remote: Inet4Address): Boolean {
    if (prefix !in 8..30 || remote == local || !remote.isSiteLocalAddress) return false
    fun number(ip: Inet4Address) = ip.address.fold(0) { n, b -> (n shl 8) or (b.toInt() and 255) }
    val hosts = -1 ushr prefix
    val target = number(remote)
    return ((target xor number(local)) and hosts.inv()) == 0 && (target and hosts) !in listOf(0, hosts)
}

internal fun SetupEndpoint.ipv4() = InetAddress.getByAddress(host.split('.').map { it.toInt().toByte() }.toByteArray()) as Inet4Address

internal data class SetupWifiPath(val name: String, val index: Int, val local: Inet4Address, val prefix: Int)

private fun wifiPaths(target: Inet4Address): Sequence<SetupWifiPath> =
    NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { net -> net.name.matches(Regex("(wlan|swlan|softap|ap)[0-9]+")) && net.isUp }
        .flatMap { net ->
            net.interfaceAddresses.mapNotNull { addr ->
                val ip = addr.address as? Inet4Address ?: return@mapNotNull null
                val prefix = addr.networkPrefixLength.toInt()
                if (onLink(ip, prefix, target)) SetupWifiPath(net.name, net.index, ip, prefix) else null
            }
        }

internal fun requireWifiNeighbor(target: Inet4Address) {
    check(wifiPaths(target).any())
}

// A phone hotspot may have no Android Network handle. Keep the same unambiguous link for this attempt.
internal class SetupRoute {
    private var initial: SetupWifiPath? = null

    @Synchronized
    fun verify(paths: Sequence<SetupWifiPath>): SetupWifiPath {
        val current = checkNotNull(paths.singleOrNull())
        check(initial == null || initial == current)
        initial = current
        return current
    }
}

internal class NodeSetupHttps(private val endpoint: SetupEndpoint, private val sockets: SocketFactory? = null) : SetupLink {
    private val trust = SetupTrust(endpoint)
    override val pin get() = trust.pin
    private val secret = randomBytes().toHexString()
    private val target = endpoint.ipv4()
    private val route = if (sockets == null) SetupRoute() else null

    private fun checkRoute() {
        if (route == null) requireWifiNeighbor(target) else route.verify(wifiPaths(target))
    }

    private val client by lazy {
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        OkHttpClient.Builder()
            .apply {
                if (sockets != null) {
                    socketFactory(sockets)
                } else {
                    addNetworkInterceptor { chain ->
                        val source = chain.connection()?.socket()?.localAddress
                        val path = runCatching { route?.verify(wifiPaths(target)) }.getOrNull()
                        if (path == null || source != path.local) throw IOException("Setup network changed")
                        chain.proceed(chain.request())
                    }
                }
            }
            .sslSocketFactory(tls.socketFactory, trust)
            .proxy(Proxy.NO_PROXY)
            .dns { hostname -> require(hostname == endpoint.host); listOf(target) }
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    override suspend fun post(path: String, body: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        require(path in setOf("start", "reveal", "status", "finish", "cancel"))
        checkRoute()
        val data = body.toString().encodeToByteArray()
        require(data.size <= 8192)
        val request = Request.Builder()
            .url("https://${endpoint.host}:${endpoint.port}/pair/$path")
            .header("Authorization", "Bearer $secret")
            .header("Cache-Control", "no-store")
            .header("Accept-Encoding", "identity")
            .header("Connection", "close")
            .post(object : RequestBody() {
                override fun isOneShot() = true
                override fun contentType() = "application/json".toMediaType()
                override fun contentLength() = data.size.toLong()
                override fun writeTo(sink: BufferedSink) { sink.write(data) }
            }).build()
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(IOException("Setup connection failed"))

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            check(it.code == 200 && it.body.contentType()?.subtype == "json")
                            val source = it.body.source()
                            check(!source.request(8193))
                            checkRoute()
                            Json.parseToJsonElement(source.readByteArray().decodeToString(throwOnInvalidSequence = true)) as JsonObject
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
        }
    }
}

package info.nbox

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Process
import io.nekohasekai.libbox.Libbox
import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.TimeUnit

internal data class SubscriptionResult(val profile: NativeProfile, val selected: String, val skipped: Int)

internal class SubscriptionRefresh(private val context: Context, private val dao: NativeProfileDao) {
    fun source(name: String, url: String, agent: String, viaConnection: Boolean, autoHours: Long, pin: String = "", downloadMode: String = "auto", deduplicate: Boolean = true, allowUntrusted: Boolean = false): SubscriptionSource {
        require(name.isNotBlank() && name.length <= 128)
        val target = url.trim().toHttpUrl()
        validateSubscriptionAuthority(target, pin, allowUntrusted)
        require(agent.length <= 256 && agent.all { it.code in 32..126 })
        require(autoHours == 0L || autoHours in 1L..720L)
        require(downloadMode in setOf("auto", "direct", "proxy"))
        return SubscriptionSource(UUID.randomUUID().toString(), target.toString(), agent.trim(), viaConnection, autoHours, sha256Pin = pin.trim(), downloadMode = downloadMode, deduplicate = deduplicate, allowUntrusted = allowUntrusted)
    }

    /** Caller uses an IO dispatcher. Nothing is written until the whole candidate validates. */
    suspend fun refresh(source: SubscriptionSource, name: String?, settings: Settings, existing: Boolean): SubscriptionResult {
        check(!restorePending(context)) { "Configuration restore in progress" }
        val previous = if (existing) requireNotNull(dao.profile(source.id)) else null
        val (body, usage) = download(source)
        val known = dao.allProfiles()
        val required = buildSet {
            for (owner in known) for (ref in owner.referencedHops()) {
                if (ref.profile == source.id) add(ref.node)
            }
            val references = ProfilesDatabase.get(context).routing().rules().filter { it.action == "node" }.map { it.outbound } +
                settings.defaultNode.takeIf { settings.defaultRoute == "node" }.orEmpty()
            for (token in references) {
                if (token.startsWith("{")) HopRef.read(token)?.takeIf { it.profile == source.id }?.let { add(it.node) }
            }
        }
        fun validate(profile: NativeProfile, tag: String) {
            Libbox.checkConfig(configForProfile(profile, tag, known) {
                generateBuiltInConfig(Settings(mode = settings.mode)) { error("No preset") }
            })
        }
        var input = isolateUnsupportedNodes(parseSubscriptionInput(body)) { bundle ->
            val parsed = parseNativeProfile(bundle.toString())
            validate(parsed, parsed.tags().first())
        }
        if (source.deduplicate) {
            val pinned = required + settings.node.takeIf { settings.profile == source.id }.orEmpty()
            input = input.copy(bundle = deduplicateFlatNodes(input.bundle, pinned))
        }
        val document = keepSubscriptionOrderAndReferences(mergedSubscription(previous?.document, input), previous, required)
        val parsed = parseNativeProfile(document)
        val profile = parsed.copy(id = source.id, name = name ?: requireNotNull(previous).name,
            createdAt = previous?.createdAt ?: parsed.createdAt,
            groupPosition = previous?.groupPosition ?: parsed.groupPosition, frontHop = previous?.frontHop.orEmpty(),
            landingHop = previous?.landingHop.orEmpty(), useSelector = previous?.useSelector ?: true)
        val tags = profile.tags()
        val selected = settings.node.takeIf { settings.profile == profile.id && it in tags } ?: tags.first()
        validate(profile, selected)
        val updated = source.copy(lastRefresh = System.currentTimeMillis(),
            upload = usage["upload"] ?: source.upload, download = usage["download"] ?: source.download,
            total = usage["total"] ?: source.total, expiresAt = usage["expire"] ?: source.expiresAt)
        check(!restorePending(context)) { "Configuration restore in progress" }
        if (previous == null) dao.addSubscription(profile, updated) else dao.replaceSubscription(profile, updated, source, previous)
        return SubscriptionResult(profile, selected, input.problems)
    }

    suspend fun edit(previous: SubscriptionSource, name: String, link: String, agent: String,
        connectedOnly: Boolean, hours: Long, pin: String, mode: String, deduplicate: Boolean, allowUntrusted: Boolean): SubscriptionSource {
        val validated = source(name, link, agent, connectedOnly, hours, pin, mode, deduplicate, allowUntrusted)
        check(dao.profile(previous.id) != null)
        val same = validated.url == previous.url
        val replacement = previous.copy(url = validated.url, userAgent = validated.userAgent,
            connectedOnly = validated.connectedOnly, autoHours = validated.autoHours, sha256Pin = validated.sha256Pin,
            downloadMode = validated.downloadMode, deduplicate = validated.deduplicate, allowUntrusted = validated.allowUntrusted,
            lastRefresh = if (same) previous.lastRefresh else 0,
            upload = if (same) previous.upload else null, download = if (same) previous.download else null,
            total = if (same) previous.total else null, expiresAt = if (same) previous.expiresAt else null)
        dao.editSubscription(replacement, previous, name)
        return replacement
    }

    private fun download(source: SubscriptionSource): Pair<String, Map<String, Long>> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val current = if (source.connectedOnly || source.downloadMode != "direct") TunnelService.state(context) else null
        val running = current?.phase == "running"
        if (source.connectedOnly) check(running) { "Nbox must be connected before refreshing" }
        val useProxy = when (source.downloadMode) {
            "auto" -> running
            "direct" -> false
            "proxy" -> { check(running); true }
            else -> error("Invalid download mode")
        }
        val state = current.takeIf { useProxy || source.connectedOnly }
        fun checkUnchangedConnection() {
            if (state == null) return
            val latest = TunnelService.state(context)
            check(latest.phase == "running" && latest.started == state.started &&
                latest.interfaceName == state.interfaceName) { "Nbox connection changed" }
        }
        val origin = source.url.toHttpUrl()
        validateSubscriptionAuthority(origin, source.sha256Pin, source.allowUntrusted)
        // A redirect response can be followed by a socket close with no Connection header (HTTP/1.0).
        val builder = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .connectTimeout(12, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS).retryOnConnectionFailure(false)
        fun useNetwork(network: Network) {
            builder.proxy(Proxy.NO_PROXY).socketFactory(network.socketFactory)
                .dns(object : Dns { override fun lookup(hostname: String) = network.getAllByName(hostname).toList() })
        }
        if (useProxy) {
            check(state?.phase == "running") { "Nbox is not connected" }
            when (state?.mode) {
                "vpn" -> {
                    val network = checkNotNull(cm.activeNetwork)
                    val caps = checkNotNull(cm.getNetworkCapabilities(network))
                    // libbox reports the actual device name obtained from the open TUN FD.
                    // Compare it with Android LinkProperties instead of guessing from the default route.
                    val link = checkNotNull(cm.getLinkProperties(network))
                    val own = checkNotNull(state)
                    check(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && own.interfaceName.isNotEmpty() &&
                        own.interfaceName == link.interfaceName && VpnService.prepare(context) == null)
                    if (Build.VERSION.SDK_INT >= 30 && caps.ownerUid >= 0) check(caps.ownerUid == Process.myUid())
                    useNetwork(network)
                }
                "proxy" -> {
                    val inbounds = JSONObject(readRunConfig(context)).getJSONArray("inbounds")
                    val port = (0 until inbounds.length()).asSequence().map(inbounds::getJSONObject).firstOrNull {
                        it.optString("type") in setOf("http", "mixed") && it.optString("listen") in setOf("127.0.0.1", "0.0.0.0", "::") &&
                            (it.optJSONArray("users")?.length() ?: 0) == 0
                    }?.optInt("listen_port") ?: error("Nbox has no usable local HTTP proxy")
                    require(port in 1..65535)
                    builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
                }
                else -> error("No usable connection")
            }
        } else {
            val physical = (listOfNotNull(cm.activeNetwork) + cm.allNetworks).distinct().firstOrNull {
                val caps = cm.getNetworkCapabilities(it) ?: return@firstOrNull false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            } ?: error("No direct network")
            if (origin.isHttps && !source.allowUntrusted && cm.defaultProxy == null && cm.getLinkProperties(physical)?.httpProxy == null) {
                checkUnchangedConnection()
                return DirectSubscriptionTransport(context, physical).download(origin, source).also {
                    checkUnchangedConnection()
                }
            }
            // A system proxy never becomes part of the subscribed request's route.
            useNetwork(physical)
        }
        if (source.sha256Pin.isNotEmpty()) builder.certificatePinner(
            CertificatePinner.Builder().add(origin.host, source.sha256Pin).build())
        if (source.allowUntrusted) {
            // Explicit per-source opt-in; OkHttp's hostname checks still apply. Redirects
            // cannot carry this exception, or Basic credentials, to another authority.
            val trust = object : javax.net.ssl.X509TrustManager {
                override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, auth: String) {
                    throw java.security.cert.CertificateException("Client certificates are not accepted by this verifier")
                }
                override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, auth: String) {
                    require(chain.isNotEmpty())
                    chain.first().checkValidity()
                }
                override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
            }
            val tls = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            builder.sslSocketFactory(tls.socketFactory, trust)
        }
        val client = builder.build()
        var url = origin.newBuilder().username("").password("").build()
        try {
            repeat(6) { attempt ->
                checkUnchangedConnection()
                val request = Request.Builder().url(url)
                    .header("User-Agent", source.userAgent.ifBlank { "Nbox/${BuildConfig.VERSION_NAME}" })
                if ((origin.username.isNotEmpty() || origin.password.isNotEmpty()) &&
                    origin.host == url.host && origin.port == url.port && origin.scheme == url.scheme) {
                    request.header("Authorization", Credentials.basic(origin.username, origin.password, Charsets.UTF_8))
                }
                client.newCall(request.build()).execute().use { response ->
                    if (response.isRedirect) {
                        check(attempt < 5)
                        val next = response.header("Location")?.let(url::resolve) ?: error("Invalid redirect")
                        check(!url.isHttps || next.isHttps) { "HTTPS downgrade is disabled" }
                        check(next.encodedUsername.isEmpty() && next.encodedPassword.isEmpty())
                        if (source.sha256Pin.isNotEmpty() || source.allowUntrusted) check(next.host == origin.host && next.port == origin.port)
                        url = next
                    } else {
                        check(response.isSuccessful)
                        val body = checkNotNull(response.body)
                        check(body.contentLength() <= MAX_CONFIG_BYTES)
                        val bytes = body.source().let { stream ->
                            val data = okio.Buffer()
                            while (true) {
                                val n = stream.read(data, 8192L)
                                if (n < 0) break
                                check(data.size <= MAX_CONFIG_BYTES)
                            }
                            data.readByteArray()
                        }
                        checkUnchangedConnection()
                        return decodeSubscriptionText(bytes) to parseSubscriptionUsage(response.header("Subscription-Userinfo"))
                    }
                }
            }
            error("Too many redirects")
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}


internal fun validateSubscriptionAuthority(url: HttpUrl, pin: String, allowUntrusted: Boolean = false) {
    if (allowUntrusted) require(url.isHttps && pin.isBlank())
    require(url.fragment == null)
    if (url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty()) require(url.isHttps)
    val trimmed = pin.trim()
    if (trimmed.isNotEmpty()) {
        require(url.isHttps && trimmed.startsWith("sha256/"))
        val data = java.util.Base64.getDecoder().decode(trimmed.substringAfter('/'))
        require(data.size == 32)
    }
}


internal fun decodeSubscriptionText(bytes: ByteArray): String =
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()

internal fun parseSubscriptionUsage(header: String?): Map<String, Long> = header.orEmpty().split(';').mapNotNull {
    val key = it.substringBefore('=').trim().lowercase(java.util.Locale.ROOT)
    val value = it.substringAfter('=', "").trim().toLongOrNull()
    if (key in setOf("upload", "download", "total", "expire") && value != null && value >= 0) key to value else null
}.toMap()

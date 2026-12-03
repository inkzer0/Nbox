package info.nbox

import android.content.Context
import android.net.Network
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.CronetProvider
import org.chromium.net.ExperimentalCronetEngine
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The old HTTP/3/ECH path applied to direct HTTPS subscription requests; connected-only
 * subscriptions stay on the independently constrained VPN/local proxy downloader.
 * Use the packaged native provider, not Play Services or the URLConnection fallback.
 */
internal class DirectSubscriptionTransport(private val context: Context, private val network: Network) {
    fun download(initial: HttpUrl, source: SubscriptionSource): Pair<String, Map<String, Long>> {
        require(initial.isHttps && initial.host.isNotBlank())
        val provider = CronetProvider.getAllProviders(context).firstOrNull {
            it.name == CronetProvider.PROVIDER_NAME_APP_PACKAGED && it.isEnabled
        } ?: error("Native subscription transport unavailable")
        val builder = provider.createBuilder() as? ExperimentalCronetEngine.Builder
            ?: error("Native subscription transport options unavailable")
        builder.enableHttp2(true)
        builder.enableQuic(true)
        builder.enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISABLED, 0)
        // Use Chromium's HTTPS/SVCB resolver path. Presence of these options is not proof
        // of ECH negotiation; the acceptance fixture checks it separately per Android API.
        builder.setExperimentalOptions(JSONObject()
            .put("enable_telemetry", false)
            .put("AsyncDNS", JSONObject().put("enable", true))
            .put("UseDnsHttpsSvcb", JSONObject().put("use_alpn", true)).toString())
        if (source.sha256Pin.isNotEmpty()) {
            val digest = java.util.Base64.getDecoder().decode(source.sha256Pin.substringAfter('/'))
            builder.enablePublicKeyPinningBypassForLocalTrustAnchors(false)
            builder.addPublicKeyPins(initial.host, setOf(digest), false, Date(253402300799000L))
        }
        // Try HTTP/3 on first contact without requiring a prior cached Alt-Svc response.
        if (!initial.host.contains(':') && initial.host.any(Char::isLetter)) builder.addQuicHint(initial.host, initial.port, initial.port)
        val engine = builder.build()
        val callbackExecutor = Executors.newSingleThreadExecutor()
        try {
            engine.bindToNetwork(network.networkHandle)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            var url = initial.newBuilder().username("").password("").build()
            repeat(6) { hops ->
                val remaining = deadline - System.nanoTime()
                check(remaining > 0)
                val request = execute(engine, callbackExecutor, url, initial, source.userAgent, remaining)
                if (request.redirect != null) {
                    check(hops < 5)
                    val next = request.redirect.toHttpUrl()
                    check(next.isHttps && next.fragment == null && next.username.isEmpty() && next.password.isEmpty())
                    if (source.sha256Pin.isNotEmpty()) check(next.host == initial.host && next.port == initial.port)
                    url = next
                } else {
                    return decodeSubscriptionText(requireNotNull(request.body)) to parseSubscriptionUsage(request.usage)
                }
            }
            error("Subscription redirect limit exceeded")
        } finally {
            runCatching { engine.shutdown() }
            callbackExecutor.shutdown()
        }
    }

    private data class Reply(val redirect: String? = null, val usage: String? = null, val body: ByteArray? = null)
    private fun execute(engine: CronetEngine, executor: java.util.concurrent.Executor, url: HttpUrl, origin: HttpUrl,
        agent: String, remaining: Long,
    ): Reply {
        val result = CompletableFuture<Reply>()
        val finished = CompletableFuture<Unit>()
        val data = ByteArrayOutputStream()
        val callback = object : UrlRequest.Callback() {
            override fun onRedirectReceived(request: UrlRequest, info: UrlResponseInfo, location: String) {
                result.complete(Reply(redirect = location))
                request.cancel()
            }
            override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                if (info.httpStatusCode !in 200..299) {
                    result.completeExceptionally(IOException("Subscription response was not successful"))
                    request.cancel()
                } else request.read(ByteBuffer.allocateDirect(16 * 1024))
            }
            override fun onReadCompleted(request: UrlRequest, info: UrlResponseInfo, buffer: ByteBuffer) {
                buffer.flip()
                val size = buffer.remaining()
                if (data.size() + size > MAX_CONFIG_BYTES) {
                    result.completeExceptionally(IOException("Subscription response was too large"))
                    request.cancel()
                    return
                }
                val bytes = ByteArray(size)
                buffer.get(bytes)
                data.write(bytes)
                buffer.clear()
                request.read(buffer)
            }
            override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                val usage = info.allHeaders.entries.firstOrNull { it.key.equals("Subscription-Userinfo", true) }
                    ?.value?.firstOrNull()
                result.complete(Reply(usage = usage, body = data.toByteArray()))
                finished.complete(Unit)
            }
            override fun onFailed(request: UrlRequest, info: UrlResponseInfo?, error: CronetException) {
                result.completeExceptionally(IOException("Native subscription download failed"))
                finished.complete(Unit)
            }
            override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                result.completeExceptionally(IOException("Native subscription download canceled"))
                finished.complete(Unit)
            }
        }
        val builder = engine.newUrlRequestBuilder(url.toString(), callback, executor)
            .setHttpMethod("GET").addHeader("User-Agent", agent.ifBlank { "Nbox/${BuildConfig.VERSION_NAME}" }).disableCache()
        if ((origin.username.isNotEmpty() || origin.password.isNotEmpty()) &&
            origin.host == url.host && origin.port == url.port && origin.scheme == url.scheme) {
            builder.addHeader("Authorization", okhttp3.Credentials.basic(origin.username, origin.password, Charsets.UTF_8))
        }
        val request = builder.build()
        request.start()
        return try { result.get(remaining, TimeUnit.NANOSECONDS) }
        finally {
            if (!request.isDone) request.cancel()
            runCatching { finished.get(2, TimeUnit.SECONDS) }
        }
    }
}

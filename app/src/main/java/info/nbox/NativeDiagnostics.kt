package info.nbox

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.nekohasekai.libbox.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal fun checkedProbeUrl(value: String): String {
    val text = value.trim()
    if (text.isEmpty()) return ""
    require(text.length <= 2048)
    val parsed = requireNotNull(text.toHttpUrlOrNull())
    require(parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.fragment == null)
    return parsed.toString()
}

private const val TEST_DIRECT = "direct"
internal const val NATIVE_PROBE_BATCH = 10 // sing-box dispatches ten probes concurrently.

internal data class DiagnosticConfig(val content: String, val outbound: String)

internal fun diagnosticConfig(profile: NativeProfile?, profiles: List<NativeProfile>, tags: List<String>, url: String,
    selected: String): DiagnosticConfig {
    val generic = { generateBuiltInConfig(Settings(mode = "proxy")) { error("No diagnostic preset") } }
    val cfg = if (profile == null) JSONObject(generic()) else {
        require(!profile.full)
        val active = selected.takeIf { it in profile.tags() } ?: profile.tags().first()
        JSONObject(configForProfile(profile, active, profiles, generated = generic))
    }
    // Temporary native test instances must not establish a VPN or open data listeners.
    cfg.put("inbounds", JSONArray())
    cfg.remove("experimental")
    // The temporary instance delegates socket protection to the running VPN when applicable.
    cfg.getJSONObject("route").put("auto_detect_interface", true)
    if (tags.isEmpty()) return DiagnosticConfig(cfg.toString(), cfg.getJSONObject("route").getString("final"))
    val outbounds = cfg.getJSONArray("outbounds")
    val used = cfg.optJSONArray("endpoints")?.let { arr ->
        (0 until arr.length()).map { arr.getJSONObject(it).getString("tag") }.toSet()
    }.orEmpty() + (0 until outbounds.length()).map { outbounds.getJSONObject(it).getString("tag") }
    require(tags.all { it in used } || (profile == null && tags == listOf(TEST_DIRECT)))
    val tag = generateSequence("nbox-diagnostic") { "${it}_" }.first { it !in used }
    outbounds.put(JSONObject().put("type", "urltest").put("tag", tag)
        .put("outbounds", JSONArray(tags)).also { if (url.isNotEmpty()) it.put("url", checkedProbeUrl(url)) })
    return DiagnosticConfig(cfg.toString(), tag)
}

internal class NativeLatency : CommandClientHandler {
    private val seen = ConcurrentHashMap<String, Pair<Long, Int>>()
    override fun writeOutbounds(message: OutboundGroupItemIterator) {
        while (message.hasNext()) {
            val row = message.next()
            seen[row.tag] = row.getURLTestTime() to row.getURLTestDelay()
        }
    }
    fun test(group: String, nodes: List<String>, automatic: Boolean = false): JSONObject {
        require(nodes.size in 1..NATIVE_PROBE_BATCH)
        val client = Libbox.newCommandClient(this, CommandClientOptions().apply {
            addCommand(Libbox.CommandOutbounds)
            statusInterval = 1_000_000_000L
        })
        try {
            client.connect()
            val previous = if (automatic) emptyMap() else {
                val baselineDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (nodes.none(seen::containsKey) && System.nanoTime() < baselineDeadline) Thread.sleep(100)
                val baseline = nodes.associateWith { seen[it] }
                Libbox.newStandaloneCommandClient().urlTest(
                    if (nodes.size == 1) nodes.single() else group.also { require(it.isNotBlank()) })
                baseline
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
            fun result(node: String): Int? = seen[node]?.let { value ->
                if (value != previous[node] && value.first > 0 && value.second > 0) value.second else null
            }
            while (System.nanoTime() < deadline && nodes.any { result(it) == null }) Thread.sleep(150)
            return JSONObject().apply { for (node in nodes) put(node, result(node) ?: JSONObject.NULL) }
        } finally { runCatching { client.disconnect() } }
    }
    override fun connected() = Unit
    override fun disconnected(message: String) = Unit
    override fun setDefaultLogLevel(level: Int) = Unit
    override fun clearLogs() = Unit
    override fun writeLogs(messageList: LogIterator) = Unit
    override fun writeGroups(message: OutboundGroupIterator) = Unit
    override fun writeStatus(message: StatusMessage) = Unit
    override fun initializeClashMode(modeList: StringIterator, currentMode: String) = Unit
    override fun updateClashMode(newMode: String) = Unit
    override fun writeConnectionEvents(events: ConnectionEvents) = Unit
}

internal fun nativeStun(outbound: String): JSONObject {
    val future = CompletableFuture<JSONObject>()
    val client = Libbox.newStandaloneCommandClient()
    val request = client.startSTUNTest("", outbound, object : STUNTestHandler {
        override fun onError(message: String) { future.completeExceptionally(IllegalStateException("STUN failed")) }
        override fun onProgress(progress: STUNTestProgress) = Unit
        override fun onResult(result: STUNTestResult) {
            future.complete(JSONObject().put("address", result.externalAddr).put("latency", result.latencyMs)
                .put("mapping", result.getNATMapping()).put("filtering", result.getNATFiltering())
                .put("supported", result.getNATTypeSupported()))
        }
    })
    return try { future.get(17, TimeUnit.SECONDS) } finally { runCatching { request.close() } }
}

internal fun executeDiagnostics(method: String, extras: Bundle?): JSONObject {
    if (method == "diagnostic-stun") return nativeStun(extras?.getString("group").orEmpty())
    val nodes = extras?.getStringArray("nodes").orEmpty().toList()
    return NativeLatency().test(extras?.getString("group").orEmpty(), nodes, extras?.getBoolean("automatic") == true)
}

private object DiagnosticLock
/** Separate process so this temporary official core cannot replace the live command server. */
class DiagnosticProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method !in setOf("diagnostic-latency", "diagnostic-stun")) return super.call(method, arg, extras) ?: Bundle()
        val result = synchronized(DiagnosticLock) {
            runCatching {
                val ctx = requireNotNull(context)
                val live = TunnelService.state(ctx)
                val running = extras?.getBoolean("running") == true
                check(if (running) live.phase == "running" && live.started == extras?.getLong("started")
                    else live.phase in setOf("stopped", "error"))
                val protection: ((Int) -> Boolean)? = if (running && live.mode == "vpn") { fd ->
                    ParcelFileDescriptor.fromFd(fd).use {
                        val extras = Bundle().apply { putParcelable("fd", it) }
                        ctx.contentResolver.call(Uri.parse("content://${ctx.packageName}.tunnel"), "diagnostic-protect", null, extras)
                            ?.getBoolean("protected") == true
                    }
                } else null
                val cfg = requireNotNull(extras?.getString("config"))
                require(cfg.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES)
                val directory = File(ctx.cacheDir, "diagnostic-core").apply { check(isDirectory || mkdirs()) }
                Libbox.setup(SetupOptions().apply {
                    basePath = directory.path; workingPath = directory.path; tempPath = directory.path
                    logMaxLines = 0
                    crashReportSource = "diagnostics"
                })
                Libbox.checkConfig(cfg)
                val server = Libbox.newCommandServer(diagnosticCommands, CorePlatform(ctx, false, protection))
                try {
                    server.start()
                    server.startOrReloadService(cfg, OverrideOptions())
                    executeDiagnostics(method, extras).toString()
                } finally {
                    runCatching { server.closeService() }
                    runCatching { server.close() }
                }
            }.getOrNull()
        }
        return Bundle().apply { putString("result", result) }
    }

    private val diagnosticCommands = object : CommandServerHandler {
        override fun serviceStop() = Unit
        override fun serviceReload() = Unit
        override fun getSystemProxyStatus() = SystemProxyStatus()
        override fun setSystemProxyEnabled(enabled: Boolean) = Unit
        override fun triggerNativeCrash() { error("Disabled") }
        override fun writeDebugMessage(message: String) = Unit
        override fun connectSSHAgent(): Int = error("Disabled")
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

internal suspend fun callDiagnostics(context: android.content.Context, state: RunningState, profile: NativeProfile?,
    method: String, tags: List<String> = emptyList(), url: String = "", selected: String = ""): JSONObject {
    val online = state.phase == "running"
    check(online || state.phase in setOf("stopped", "error"))
    val nativeGroup = profile?.takeUnless { it.full }
    if (profile?.full == true) {
        check(online && method == "diagnostic-stun")
    }
    val spec = if (online) readRunSpec(context) else null
    val liveGroup = nativeGroup?.takeIf { it.useSelector }?.let { selectorTag(it) }.orEmpty()
    val live = online && spec?.profile.orEmpty() == profile?.id.orEmpty() &&
        (method == "diagnostic-stun" || (url.isEmpty() && nativeGroup != null && nativeGroup.chainLanding.isEmpty() && liveGroup.isNotEmpty() && liveGroup == spec?.group &&
            (tags.size == 1 || tags.size == nativeGroup.tags().size) &&
            spec?.config?.let { json ->
                val arr = JSONObject(json).optJSONArray("outbounds") ?: return@let false
                (0 until arr.length()).asSequence().map(arr::getJSONObject)
                    .firstOrNull { it.optString("tag") == liveGroup }?.optJSONArray("outbounds")?.let { choices ->
                        tags.all { tag -> (0 until choices.length()).any { choices.optString(it) == tag } }
                    } == true
            } == true))
    val suffix = if (live) "tunnel" else "diagnostics"
    val args = Bundle().apply {
        putString("group", spec?.group.orEmpty())
        putString("profile", profile?.id.orEmpty())
        putStringArray("nodes", tags.toTypedArray())
        if (!live) {
            val draft = diagnosticConfig(nativeGroup, ProfilesDatabase.get(context).profiles().allProfiles(), tags, url, selected)
            putString("config", draft.content)
            putString("group", draft.outbound)
            putBoolean("automatic", tags.isNotEmpty())
            putBoolean("running", online)
            putLong("started", state.started)
        }
    }
    val value = context.contentResolver
        .call(Uri.parse("content://${context.packageName}.$suffix"), method, null, args)?.getString("result")
    return JSONObject(requireNotNull(value))
}

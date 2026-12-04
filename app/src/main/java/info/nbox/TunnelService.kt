package info.nbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.IntentFilter
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.net.IpPrefix
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import io.nekohasekai.libbox.*
import java.io.File
import java.net.InetAddress
import java.util.concurrent.Executors

internal data class RunningState(
    val phase: String = "stopped", val started: Long = 0, val traffic: Boolean = false,
    val up: Long = 0, val down: Long = 0, val upTotal: Long = 0, val downTotal: Long = 0,
    val mode: String = "", val error: String = "", val interfaceName: String = "", val nodeLabel: String = ""
)

internal fun callNboxProvider(context: Context, method: String, arg: String? = null, extras: Bundle? = null,
    process: String = "tunnel"): Bundle? {
    val uri = Uri.parse("content://${context.packageName}.$process")
    // A provider process can time out or die independently of its caller.
    return try {
        context.contentResolver.acquireUnstableContentProviderClient(uri)?.use { it.call(method, arg, extras) }
    } catch (_: RemoteException) {
        null
    }
}

private object TunnelState {
    val logs = SafeDiagnosticLog()
    private val telemetryLock = Any()
    @Volatile var telemetry: ServiceTelemetry? = null
        private set
    @Volatile var closeConnections: ((String?) -> Boolean)? = null
    @Volatile var protectDiagnostic: ((Int) -> Boolean)? = null
    @Volatile var select: ((String, String) -> Boolean)? = null
    @Volatile var value = RunningState()
    fun traffic(context: Context): ServiceTelemetry = telemetry ?: synchronized(telemetryLock) {
        telemetry ?: ServiceTelemetry(context.applicationContext).also { telemetry = it }
    }

    @Synchronized fun updateIfRunning(session: () -> Boolean, message: StatusMessage) {
        val s = value
        if (!session() || s.phase != "running") return
        value = s.copy(traffic = message.trafficAvailable, up = message.uplink,
            down = message.downlink, upTotal = message.uplinkTotal, downTotal = message.downlinkTotal)
    }
    @Synchronized fun updateTunName(name: String) {
        if (value.phase == "running" && value.mode == "vpn") value = value.copy(interfaceName = name)
    }
    @Synchronized fun updateNode(session: () -> Boolean, node: String) {
        if (session() && value.phase == "running") value = value.copy(nodeLabel = node)
    }
    @Synchronized fun set(state: RunningState) { value = state }
    fun bundle() = Bundle().apply {
        val s = value
        putString("phase", s.phase); putLong("started", s.started); putBoolean("traffic", s.traffic)
        putLong("up", s.up); putLong("down", s.down); putLong("upTotal", s.upTotal); putLong("downTotal", s.downTotal)
        putString("mode", s.mode); putString("error", s.error); putString("interfaceName", s.interfaceName); putString("nodeLabel", s.nodeLabel)
    }
}

/** Non-exported IPC endpoint. Never returns configuration, logs or credentials. */
class StatusProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle = when (method) {
        "status" -> TunnelState.bundle()
        "select-node" -> Bundle().apply {
            val profile = extras?.getString("profile").orEmpty()
            val outbound = extras?.getString("outbound").orEmpty()
            putBoolean("selected", TunnelState.select?.invoke(profile, outbound) == true)
        }
        "diagnostic-protect" -> Bundle().apply {
            @Suppress("DEPRECATION")
            val descriptor = extras?.getParcelable<android.os.ParcelFileDescriptor>("fd")
            putBoolean("protected", descriptor?.use { TunnelState.protectDiagnostic?.invoke(it.fd) == true } == true)
        }
        "connections" -> Bundle().apply { putString("rows", TunnelState.telemetry?.connectionJson() ?: "[]") }
        "traffic-totals" -> Bundle().apply {
            val profile = extras?.getString("profile").orEmpty()
            val tag = extras?.getString("tag").orEmpty()
            val telemetry = TunnelState.traffic(requireNotNull(context))
            val stats = telemetry.stats()
            val direct = telemetry.directStats()
            val node = telemetry.nodeStats(profile, tag)
            putLong("totalUp", stats.up); putLong("totalDown", stats.down)
            putLong("directUp", direct.up); putLong("directDown", direct.down)
            putLong("nodeUp", node.up); putLong("nodeDown", node.down)
        }
        "diagnostic-logs" -> Bundle().apply { putString("entries", TunnelState.logs.contents()) }
        "diagnostic-logs-clear" -> Bundle().also { TunnelState.logs.clear() }
        "diagnostic-latency", "diagnostic-stun" -> Bundle().apply {
            putString("result", runCatching {
                val ctx = requireNotNull(context)
                check(TunnelState.value.phase == "running")
                val spec = readRunSpec(ctx)
                val group = extras?.getString("group").orEmpty()
                val profile = extras?.getString("profile").orEmpty()
                check((group.isEmpty() && profile.isEmpty() && method == "diagnostic-stun") ||
                    (spec.group == group && spec.profile == profile))
                if (method == "diagnostic-stun") {
                    val final = org.json.JSONObject(spec.config).optJSONObject("route")?.optString("final").orEmpty()
                    nativeStun(final).toString()
                } else executeDiagnostics(method, extras).toString()
            }.getOrNull())
        }
        "close-connection" -> Bundle().apply {
            putBoolean("closed", TunnelState.closeConnections?.invoke(arg) == true)
        }
        else -> super.call(method, arg, extras) ?: Bundle()
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}

class TunnelService : VpnService() {
    private var server: CommandServer? = null
    private var reader: CommandClient? = null
    private var tun: ParcelFileDescriptor? = null
    private val telemetry by lazy { TunnelState.traffic(this) }
    private var notifiedAt = 0L
    private var idleReceiverRegistered = false
    private var restartAlwaysOn = false
    @Volatile private var foregroundProfile = ""
    @Volatile private var foregroundDirect = true
    @Volatile private var generation = 0L
    @Volatile private var metered = false
    @Volatile private var tunName = ""
    @Volatile private var stopping = false
    @Volatile private var tunStartError: String? = null

    private val idleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val pm = getSystemService(android.os.PowerManager::class.java)
            worker.execute { runCatching { if (pm.isDeviceIdleMode) server?.pause() else server?.wake() } }
        }
    }

    private fun registerIdleReceiver() {
        if (idleReceiverRegistered) return
        val filter = IntentFilter(android.os.PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(idleReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(idleReceiver, filter)
        idleReceiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val incoming = intent?.action
        val verifyAlwaysOn = incoming == ACTION_RESUME_ALWAYS_ON || intent == null
        val systemStart = incoming == SERVICE_INTERFACE || verifyAlwaysOn
        val action = if (systemStart) ACTION_RESUME_SAVED else incoming
        when (action) {
            ACTION_STOP -> requestStop()
            ACTION_START, ACTION_RESUME_SAVED -> {
                val state = TunnelState.value
                if (state.phase != "stopped" && state.phase != "error") {
                    if (systemStart && state.mode == "vpn" && !stopping) restartAlwaysOn = true
                    return if (restartAlwaysOn) START_STICKY else START_NOT_STICKY
                }
                val mode = if (!systemStart && intent?.getStringExtra("mode") == "proxy") "proxy" else "vpn"
                stopping = false
                restartAlwaysOn = systemStart
                tunName = ""
                tunStartError = null
                val session = ++generation
                TunnelState.set(RunningState(phase = "starting", mode = mode))
                try {
                    if (Build.VERSION.SDK_INT >= 34) {
                        val type = if (mode == "vpn") ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                            else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                        startForeground(1, notification(term(R.string.nx_087739b986a2)), type)
                    } else startForeground(1, notification(term(R.string.nx_087739b986a2)))
                } catch (_: Exception) {
                    TunnelState.set(RunningState(phase = "error", error = term(R.string.nx_414682f3d262)))
                    stopSelf()
                    return START_NOT_STICKY
                }
                val useSaved = action == ACTION_RESUME_SAVED
                mainExecutor.execute { if (generation == session) runCatching { registerIdleReceiver() } }
                worker.execute { startCore(session, mode, useSaved, requireAlwaysOn = verifyAlwaysOn) }
                return if (restartAlwaysOn) START_STICKY else START_NOT_STICKY
            }
            else -> if (TunnelState.value.phase == "stopped") stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startCore(session: Long, requestedMode: String, useSaved: Boolean, requireAlwaysOn: Boolean) {
        try {
            if (requireAlwaysOn) {
                // On older Android versions isAlwaysOn() also requires an established tunnel.
                val configured = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R) {
                    isSystemAlwaysOnVpnOnOlderAndroid(this)
                } else isAlwaysOn
                if (!configured) {
                    mainExecutor.execute { if (generation == session) requestStop() }
                    return
                }
            }
            val base = File(filesDir, "nbox-core").apply { check(isDirectory || mkdirs()) }
            val cache = File(cacheDir, "nbox-core").apply { check(isDirectory || mkdirs()) }
            val spec = if (useSaved) kotlinx.coroutines.runBlocking {
                freshRuntimeSpec(this@TunnelService, requireNotNull(savedSuccessfulConfig(this@TunnelService, requestedMode == "vpn")))
            } else {
                check(!restorePending(this))
                readRunSpec(this)
            }
            val config = spec.config
            metered = spec.metered
            require(configMode(config) == requestedMode)
            if (requestedMode == "vpn") check(prepare(this) == null)
            if (useSaved) writeRunSpec(this, spec)
            check(generation == session)
            Libbox.setup(SetupOptions().apply {
                basePath = base.path
                workingPath = File(base, "work").path
                tempPath = cache.path
                crashReportSource = "android"
                appVersion = BuildConfig.VERSION_NAME
                appMarketingVersion = BuildConfig.VERSION_NAME
                logMaxLines = 100
            })
            Libbox.checkConfig(config)
            telemetry.newSession(spec.profile, spec.recordNode)
            foregroundProfile = spec.profileLabel.takeIf { spec.notifyGroup }.orEmpty()
            foregroundDirect = spec.notifyDirect
            if (generation != session) return
            val created = Libbox.newCommandServer(commands, CorePlatform(this, requestedMode == "vpn"))
            server = created
            created.start()
            created.startOrReloadService(config, OverrideOptions())
            if (generation != session) return
            if (spec.profile.isNotEmpty() && spec.group.isNotEmpty()) {
                TunnelState.select = { profile, node ->
                    // Binder calls serialize with start/stop, and never accept an unrelated profile.
                    if (profile != spec.profile || generation != session || node.isBlank()) false else
                        runCatching {
                            worker.submit<Boolean> {
                                if (generation != session || TunnelState.value.phase != "running") return@submit false
                                val actual = readRunSpec(this)
                                if (actual.profile != profile || actual.group != spec.group) return@submit false
                                val cfg = org.json.JSONObject(actual.config)
                                val array = cfg.getJSONArray("outbounds")
                                val group = (0 until array.length()).asSequence().map(array::getJSONObject)
                                    .first { it.optString("tag") == spec.group && it.optString("type") == "selector" }
                                val choices = group.getJSONArray("outbounds")
                                if ((0 until choices.length()).none { choices.getString(it) == node }) return@submit false
                                Libbox.newStandaloneCommandClient().selectOutbound(spec.group, node)
                                TunnelState.updateNode({ generation == session }, node)
                                group.put("default", node)
                                val latest = actual.copy(config = cfg.toString(), nodeLabel = node)
                                runCatching { writeRunSpec(this, latest); storeSuccessfulConfig(this, latest, requestedMode) }
                                true
                            }.get(12, java.util.concurrent.TimeUnit.SECONDS)
                        }.getOrDefault(false)
                }
            }
            TunnelState.closeConnections = { id ->
                runCatching {
                    worker.submit<Boolean> {
                        if (generation != session || TunnelState.value.phase != "running") return@submit false
                        val client = Libbox.newStandaloneCommandClient()
                        if (id.isNullOrBlank()) client.closeConnections()
                        else {
                            if (!telemetry.hasConnection(id)) return@submit false
                            client.closeConnection(id)
                        }
                        true
                    }.get(12, java.util.concurrent.TimeUnit.SECONDS)
                }.getOrDefault(false)
            }
            if (requestedMode == "vpn") TunnelState.protectDiagnostic = { fd ->
                generation == session && TunnelState.value.phase == "running" && protect(fd)
            }
            if (!publishRunning(session, requestedMode, spec.nodeLabel)) return
            runCatching { storeSuccessfulConfig(this, spec, requestedMode) }
            runCatching { getSystemService(NotificationManager::class.java).notify(1, notification(term(R.string.nx_1f0eb99b7ed0))) }
            requestTileUpdate()
            // A status subscription failure must not restart or disrupt a healthy VPN.
            runCatching {
                val options = CommandClientOptions().apply {
                    addCommand(Libbox.CommandStatus)
                    addCommand(Libbox.CommandConnections)
                    addCommand(Libbox.CommandLog)
                    statusInterval = 1_000_000_000L
                }
                reader = Libbox.newCommandClient(StatusReader(session), options).also { it.connect() }
            }
        } catch (_: Exception) {
            closeCore()
            mainExecutor.execute {
                if (generation == session) {
                    TunnelState.set(RunningState(phase = "error", error = tunStartError ?: term(R.string.nx_695d46a17f3e)))
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    @Synchronized
    private fun publishRunning(session: Long, requestedMode: String, nodeLabel: String): Boolean {
        if (generation != session) return false
        TunnelState.set(RunningState(phase = "running", started = SystemClock.elapsedRealtime(),
            mode = requestedMode, interfaceName = tunName, nodeLabel = nodeLabel))
        return true
    }

    @Synchronized
    private fun requestStop() {
        if (stopping) return
        stopping = true
        restartAlwaysOn = false
        TunnelState.protectDiagnostic = null
        TunnelState.select = null
        TunnelState.closeConnections = null
        ++generation
        TunnelState.set(RunningState(phase = "stopping"))
        worker.execute {
            closeCore()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun closeCore() {
        runCatching { reader?.disconnect() }
        reader = null
        runCatching { server?.closeService() }
        runCatching { server?.close() }
        server = null
        runCatching { tun?.close() }
        tun = null
        tunName = ""
        runCatching { telemetry.flush(force = true); telemetry.clearConnections() }
    }

    override fun onRevoke() { mainExecutor.execute { requestStop() } }
    private fun requestTileUpdate() {
        runCatching { android.service.quicksettings.TileService.requestListeningState(this, ComponentName(this, NboxTile::class.java)) }
    }

    @Synchronized
    override fun onDestroy() {
        if (idleReceiverRegistered) runCatching { unregisterReceiver(idleReceiver) }
        stopping = true
        TunnelState.protectDiagnostic = null
        TunnelState.select = null
        TunnelState.closeConnections = null
        ++generation
        if (TunnelState.value.phase != "error") TunnelState.set(RunningState())
        worker.execute { closeCore() }
        requestTileUpdate()
        super.onDestroy()
    }

    internal fun registerCoreTun(name: String) {
        tunName = name
        val state = TunnelState.value
        if (state.phase == "running" && state.mode == "vpn" && !stopping) {
            TunnelState.updateTunName(name)
        }
    }

    internal fun establishTun(options: TunOptions): Int {
        check(prepare(this) == null) { "Android VPN permission is missing" }
        val builder = Builder().setSession("Nbox").setMtu(options.mtu).setBlocking(false).setMetered(metered)
        fun addresses(list: RoutePrefixIterator): Boolean {
            var present = false
            while (list.hasNext()) {
                val p = list.next()
                builder.addAddress(p.address(), p.prefix())
                present = true
            }
            return present
        }
        val v4 = addresses(options.inet4Address)
        val v6 = addresses(options.inet6Address)
        require(v4 || v6)
        if (options.autoRoute) {
            if (options.dnsMode.value != Libbox.DNSModeDisabled) {
                val dns = options.dnsServerAddress
                while (dns.hasNext()) builder.addDnsServer(dns.next())
            }
            fun routes(list: RoutePrefixIterator, exclude: Boolean = false): Boolean {
                var present = false
                while (list.hasNext()) {
                    val p = list.next()
                    if (exclude && Build.VERSION.SDK_INT >= 33) {
                        builder.excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                    } else if (!exclude) builder.addRoute(p.address(), p.prefix())
                    present = true
                }
                return present
            }
            if (Build.VERSION.SDK_INT >= 33) {
                if (!routes(options.inet4RouteAddress) && v4) builder.addRoute("0.0.0.0", 0)
                if (!routes(options.inet6RouteAddress) && v6) builder.addRoute("::", 0)
                routes(options.inet4RouteExcludeAddress, true)
                routes(options.inet6RouteExcludeAddress, true)
            } else {
                routes(options.inet4RouteRange)
                routes(options.inet6RouteRange)
            }
            val include = options.includePackage
            val exclude = options.excludePackage
            var requestedInclude = false
            var installedInclude = false
            while (include.hasNext()) {
                requestedInclude = true
                try {
                    builder.addAllowedApplication(include.next())
                    installedInclude = true
                } catch (_: android.content.pm.PackageManager.NameNotFoundException) { /* May have been uninstalled. */ }
            }
            if (requestedInclude && !installedInclude) {
                tunStartError = term(R.string.vpn_no_included_apps)
                error("No installed application matches the VPN allowlist")
            }
            while (exclude.hasNext()) {
                try { builder.addDisallowedApplication(exclude.next()) }
                catch (_: android.content.pm.PackageManager.NameNotFoundException) { /* An absent app has no traffic. */ }
            }
        }
        if (options.isHTTPProxyEnabled) {
            val values = options.httpProxyBypassDomain
            val bypass = buildList { while (values.hasNext()) add(values.next()) }
            builder.setHttpProxy(android.net.ProxyInfo.buildDirectProxy(options.httpProxyServer, options.httpProxyServerPort, bypass))
        }
        val next = builder.establish() ?: error("Android did not establish the TUN interface")
        val previous = tun
        tun = next
        previous?.close()
        return next.fd
    }

    private val commands = object : CommandServerHandler {
        override fun serviceStop() { mainExecutor.execute { requestStop() } }
        override fun serviceReload() { error("Restart Nbox to apply a configuration change") }
        override fun getSystemProxyStatus() = SystemProxyStatus()
        override fun setSystemProxyEnabled(enabled: Boolean) { error("No global system proxy switch") }
        override fun triggerNativeCrash() { error("Disabled") }
        override fun writeDebugMessage(message: String) = Unit
        override fun connectSSHAgent(): Int = error("SSH agent unavailable")
    }

    private inner class StatusReader(private val session: Long) : CommandClientHandler {
        override fun writeStatus(message: StatusMessage) {
            TunnelState.updateIfRunning({ generation == session }, message)
            val now = SystemClock.elapsedRealtime()
            if (generation == session && now - notifiedAt >= 15_000L) {
                notifiedAt = now
                runCatching { worker.execute {
                    if (generation != session || TunnelState.value.phase != "running") return@execute
                    runCatching { telemetry.flush() }
                    val direct = telemetry.directStats()
                    val title = foregroundProfile.ifBlank { term(R.string.nx_1f0eb99b7ed0) }
                    val label = if (foregroundDirect) term(R.string.nx_47f2973463d9, title, Libbox.formatBytes(Transfer(direct.up).add(direct.down, 0).up)) else title
                    runCatching { getSystemService(NotificationManager::class.java).notify(1, notification(label)) }
                } }
            }
        }
        override fun connected() = Unit
        override fun disconnected(message: String) = Unit
        override fun setDefaultLogLevel(level: Int) = Unit
        override fun clearLogs() { if (generation == session) TunnelState.logs.clear() }
        override fun writeLogs(messageList: LogIterator) {
            if (generation != session) return
            while (messageList.hasNext()) {
                val entry = messageList.next()
                TunnelState.logs.record(entry.level, entry.message)
            }
        }
        override fun writeGroups(message: OutboundGroupIterator) = Unit
        override fun writeOutbounds(message: OutboundGroupItemIterator) = Unit
        override fun initializeClashMode(modeList: StringIterator, currentMode: String) = Unit
        override fun updateClashMode(newMode: String) = Unit
        override fun writeConnectionEvents(events: ConnectionEvents) { if (generation == session) telemetry.events(events) }
    }

    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("connection", term(R.string.nx_b8f945ea49ff), NotificationManager.IMPORTANCE_LOW))
        val view = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, TunnelService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "connection").setSmallIcon(R.drawable.ic_nbox_status)
            .setContentTitle("Nbox").setContentText(text).setVisibility(Notification.VISIBILITY_SECRET).setOngoing(true).setContentIntent(view)
            .addAction(Notification.Action.Builder(null, term(R.string.nx_f33ac04eece6), stop).build()).build()
    }

    companion object {
        // A replacement service must wait for the previous instance to release libbox and its TUN.
        private val worker = Executors.newSingleThreadExecutor()
        const val ACTION_START = "info.nbox.START"
        const val ACTION_STOP = "info.nbox.STOP"
        const val ACTION_RESUME_SAVED = "info.nbox.RESUME"
        const val ACTION_RESUME_ALWAYS_ON = "info.nbox.RESUME_ALWAYS_ON"
        internal fun selectNode(context: Context, profile: String, tag: String): Boolean {
            return callNboxProvider(context, "select-node", extras =
                Bundle().apply { putString("profile", profile); putString("outbound", tag) })?.getBoolean("selected") == true
        }
        internal fun state(context: Context): RunningState {
            val b = callNboxProvider(context, "status")
                ?: return RunningState()
            return RunningState(b.getString("phase", "stopped"), b.getLong("started"), b.getBoolean("traffic"),
                b.getLong("up"), b.getLong("down"), b.getLong("upTotal"), b.getLong("downTotal"),
                b.getString("mode", ""), b.getString("error", ""), b.getString("interfaceName", ""), b.getString("nodeLabel", ""))
        }
    }
}

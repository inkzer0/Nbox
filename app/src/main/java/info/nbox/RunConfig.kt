package info.nbox

import android.content.Context
import android.util.AtomicFile
import androidx.datastore.preferences.core.*
import androidx.datastore.core.DataStore
import androidx.datastore.core.MultiProcessDataStoreFactory
import androidx.datastore.core.Serializer
import okio.buffer
import okio.source
import okio.sink
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal const val MAX_CONFIG_BYTES = 768 * 1024
private object RuntimePreferences {
    @Volatile private var store: DataStore<Preferences>? = null
    fun get(context: Context): DataStore<Preferences> = store ?: synchronized(this) {
        store ?: MultiProcessDataStoreFactory.create(
            serializer = object : Serializer<Preferences> {
                override val defaultValue = PreferencesSerializer.defaultValue
                override suspend fun readFrom(input: java.io.InputStream): Preferences =
                    PreferencesSerializer.readFrom(input.source().buffer())
                override suspend fun writeTo(t: Preferences, output: java.io.OutputStream) {
                    val sink = output.sink().buffer()
                    PreferencesSerializer.writeTo(t, sink)
                    sink.flush()
                }
            },
            produceFile = { context.applicationContext.preferencesDataStoreFile("nbox_settings") },
        ).also { store = it }
    }
}
internal val Context.settings get() = RuntimePreferences.get(this)
internal val profileKey = stringPreferencesKey("profile")
internal val nodeKey = stringPreferencesKey("node")
internal val vpnOptionsKey = stringPreferencesKey("vpn_options")
internal val autoStartKey = booleanPreferencesKey("vpn_on_boot")
internal val clashEnabledKey = booleanPreferencesKey("local_clash_api")
internal val clashPortKey = intPreferencesKey("local_clash_port")
internal val logLevelKey = stringPreferencesKey("core_log_level")
internal val clashTokenKey = stringPreferencesKey("local_clash_secret")
internal val modeKey = stringPreferencesKey("mode")
internal val appearanceKey = stringPreferencesKey("appearance")
internal val dynamicKey = booleanPreferencesKey("dynamic")
internal val remoteDnsKey = stringPreferencesKey("remote_dns")
internal val directDnsKey = stringPreferencesKey("direct_dns")
internal val dnsStrategyKey = stringPreferencesKey("dns_strategy")
internal val cacheKey = booleanPreferencesKey("dns_cache")
internal val fakeIpKey = booleanPreferencesKey("fake_ip")
internal val fakeIp4Key = stringPreferencesKey("fake_ip_range_v4")
internal val fakeIp6Key = stringPreferencesKey("fake_ip_range_v6")
internal val blockQuicKey = booleanPreferencesKey("block_quic")
internal val blockAdsKey = booleanPreferencesKey("block_ads")
internal val presetRoutesKey = stringSetPreferencesKey("route_presets")

internal val directDnsStrategyKey = stringPreferencesKey("dns_direct_strategy")
internal val serverDnsStrategyKey = stringPreferencesKey("dns_server_strategy")
internal val dnsRouteLinkKey = booleanPreferencesKey("dns_route_link")
internal val sniffKey = booleanPreferencesKey("sniff")
internal val defaultRouteKey = stringPreferencesKey("route_default")
internal val defaultRouteNodeKey = stringPreferencesKey("route_default_node")

internal val autoOnOpenKey = booleanPreferencesKey("auto_on_open")
internal val notifyGroupKey = booleanPreferencesKey("notification_group")
internal val notifyDirectKey = booleanPreferencesKey("notification_direct")
internal val recordNodeKey = booleanPreferencesKey("stats_per_node")
internal val probeUrlKey = stringPreferencesKey("latency_url")
internal val showServerKey = booleanPreferencesKey("show_node_server")

internal data class Settings(
    val profile: String = "", val node: String = "",
    val mode: String = "vpn", val appearance: String = "system", val dynamic: Boolean = false,
    val remoteDns: String = "1.1.1.1", val directDns: String = "system",
    val dnsStrategy: String = "", val cache: Boolean = true, val fakeIp: Boolean = false,
    val blockQuic: Boolean = false, val blockAds: Boolean = false, val presets: Set<String> = emptySet(),
    val fakeIp4: String = PRIVATE_FAKE_V4, val fakeIp6: String = PRIVATE_FAKE_V6, val autoStart: Boolean = false, val vpnOptions: VpnOptions = VpnOptions(), val clashApi: Boolean = false, val clashSecret: String = "",
    val clashPort: Int = 9090, val logLevel: String = "info",
    val directDnsStrategy: String = "", val serverDnsStrategy: String = "", val dnsRouteLink: Boolean = true,
    val sniff: Boolean = true, val defaultRoute: String = "proxy", val defaultNode: String = "",
    val autoOnOpen: Boolean = false, val notifyGroup: Boolean = true, val notifyDirect: Boolean = true,
    val recordNode: Boolean = true, val showServer: Boolean = false, val probeUrl: String = "",
)

internal val Context.settingsFlow get() = settings.data.map { p ->
    Settings(
        profile = p[profileKey].orEmpty(), node = p[nodeKey].orEmpty(),
        mode = p[modeKey] ?: "vpn", appearance = p[appearanceKey] ?: "system", dynamic = p[dynamicKey] ?: false,
        remoteDns = p[remoteDnsKey] ?: "1.1.1.1", directDns = p[directDnsKey] ?: "system",
        dnsStrategy = p[dnsStrategyKey].orEmpty(), cache = p[cacheKey] ?: true, fakeIp = p[fakeIpKey] ?: false,
        blockQuic = p[blockQuicKey] ?: false, blockAds = p[blockAdsKey] ?: false, presets = p[presetRoutesKey].orEmpty(),
        fakeIp4 = p[fakeIp4Key] ?: PRIVATE_FAKE_V4, fakeIp6 = p[fakeIp6Key] ?: PRIVATE_FAKE_V6,
        autoStart = p[autoStartKey] ?: false, vpnOptions = VpnOptions.fromJson(p[vpnOptionsKey]),
        clashApi = p[clashEnabledKey] ?: false, clashSecret = p[clashTokenKey].orEmpty(),
        clashPort = p[clashPortKey] ?: 9090, logLevel = p[logLevelKey] ?: "info",
        directDnsStrategy = p[directDnsStrategyKey].orEmpty(), serverDnsStrategy = p[serverDnsStrategyKey].orEmpty(),
        dnsRouteLink = p[dnsRouteLinkKey] ?: true, sniff = p[sniffKey] ?: true, defaultRoute = p[defaultRouteKey] ?: "proxy",
        defaultNode = p[defaultRouteNodeKey].orEmpty(),
        autoOnOpen = p[autoOnOpenKey] ?: false, notifyGroup = p[notifyGroupKey] ?: true, notifyDirect = p[notifyDirectKey] ?: true,
        recordNode = p[recordNodeKey] ?: true, showServer = p[showServerKey] ?: false, probeUrl = p[probeUrlKey].orEmpty(),
    )
}

private fun file(context: Context, name: String) = AtomicFile(File(context.filesDir, "nbox-$name.json"))
internal data class RuntimeSpec(
    val config: String, val metered: Boolean = false, val profile: String = "", val group: String = "", val profileLabel: String = "",
    val notifyGroup: Boolean = true, val notifyDirect: Boolean = true, val recordNode: Boolean = true, val nodeLabel: String = "",
) {
    fun json() = JSONObject().put("config", config).put("metered", metered).put("profile", profile).put("group", group).put("profileLabel", profileLabel).put("notifyGroup", notifyGroup).put("notifyDirect", notifyDirect)
        .put("recordNode", recordNode).put("nodeLabel", nodeLabel).toString()
}
/** Rebuild from current settings and profiles, keeping the last successful mode on automatic resume. */
internal suspend fun freshRuntimeSpec(context: Context, last: RuntimeSpec? = null): RuntimeSpec {
    check(!restorePending(context)) { "A configuration restore is incomplete" }
    val settings = context.settingsFlow.first()
    val prefs = if (last == null) settings else settings.copy(mode = configMode(last.config))
    check(last == null || last.profile.isEmpty() || prefs.profile.isNotEmpty()) { "The last proxy profile is no longer selected" }
    val profiles = ProfilesDatabase.get(context).profiles().allProfiles()
    val selected = prefs.profile.takeIf(String::isNotEmpty)?.let { id ->
        requireNotNull(profiles.firstOrNull { it.id == id }) { "Selected profile not available" }
    }
    // sing-box restores a cached selector choice before reading the configured default.
    // Give each generated connection its own selector so the settings chosen now take effect.
    val config = if (selected == null) ProfileConfig(builtInConfig(context, prefs))
        else buildProfileConfig(selected, prefs.node, profiles, session = java.util.UUID.randomUUID().toString()) {
            builtInConfig(context, prefs, deferRouting = true)
        }
    check(!restorePending(context)) { "A configuration restore is incomplete" }
    return RuntimeSpec(config.json, selected?.full != true && prefs.vpnOptions.metered, selected?.id.orEmpty(), config.selector,
        selected?.name.orEmpty(), prefs.notifyGroup, prefs.notifyDirect, prefs.recordNode,
        selected?.let { if (it.full) it.name else prefs.node }.orEmpty())
}

internal fun writeRunSpec(context: Context, spec: RuntimeSpec) =
    writeAtomic(file(context, "active-spec"), spec.json())
internal fun readRunSpec(context: Context) = readSpec(context, "active-spec")
internal fun readRunConfig(context: Context) = readRunSpec(context).config

internal fun storeSuccessfulConfig(context: Context, spec: RuntimeSpec, mode: String) {
    if (mode == "vpn") writeAtomic(file(context, "last-vpn-spec"), spec.json())
    writeAtomic(file(context, "last-success-spec"), spec.json())
}
internal fun savedSuccessfulConfig(context: Context, vpnOnly: Boolean): RuntimeSpec? =
    runCatching { readSpec(context, if (vpnOnly) "last-vpn-spec" else "last-success-spec") }.getOrNull()
private fun readSpec(context: Context, name: String): RuntimeSpec {
    val raw = file(context, name).openRead().bufferedReader().use { JSONObject(it.readText()) }
    return RuntimeSpec(raw.getString("config"), raw.optBoolean("metered"), raw.optString("profile"), raw.optString("group"), raw.optString("profileLabel"), raw.optBoolean("notifyGroup", true),
        raw.optBoolean("notifyDirect", true), raw.optBoolean("recordNode", true), raw.optString("nodeLabel"))
}

internal fun clearSavedConnections(context: Context) {
    for (name in listOf("active-spec", "last-vpn-spec", "last-success-spec")) file(context, name).delete()
}

private fun writeAtomic(dst: AtomicFile, value: String) {
    val data = value.toByteArray(Charsets.UTF_8)
    require(data.size <= MAX_CONFIG_BYTES * 6)
    val out = dst.startWrite()
    try {
        out.write(data)
        dst.finishWrite(out)
    } catch (e: Exception) {
        dst.failWrite(out)
        throw e
    }
}

internal fun configMode(json: String): String {
    val config = JSONObject(json)
    val inbounds = config.getJSONArray("inbounds")
    require(inbounds.length() > 0)
    val types = (0 until inbounds.length()).map { inbounds.getJSONObject(it).getString("type") }
    return if ("tun" in types) "vpn" else "proxy"
}

private fun json(vararg pairs: Pair<String, Any>): JSONObject = JSONObject().apply { pairs.forEach { (k, v) -> put(k, v) } }
private fun list(vararg values: Any) = JSONArray(values.toList())

internal suspend fun builtInConfig(context: Context, s: Settings, deferRouting: Boolean = false): String {
    val routing = ProfilesDatabase.get(context).routing().snapshot()
    val config = JSONObject(generateBuiltInConfig(s, routing) { name -> installSeed(context, name) })
    if (!deferRouting) {
        val outs = config.getJSONArray("outbounds")
        val endpoints = JSONArray()
        applyRouteChoices(config, null, emptySet(), "direct",
            outboundCopier(null, ProfilesDatabase.get(context).profiles().allProfiles(), outs, endpoints, mutableSetOf("direct")))
        if (endpoints.length() > 0) config.put("endpoints", endpoints)
        applyRemoteDnsDetour(config, "direct")
    }
    return config.toString()
}

internal fun applyRemoteDnsDetour(config: JSONObject, direct: String) {
    val final = config.getJSONObject("route").getString("final")
    val remote = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
    // sing-box refuses to start a DNS transport detoured through a plain direct outbound.
    if (final == direct) remote.remove("detour") else remote.put("detour", final)
}

private fun installSeed(context: Context, name: String): String {
    val dir = File(context.filesDir, "nbox-rulesets").apply { check(isDirectory || mkdirs()) }
    val path = File(dir, "$name.srs")
    // Replace the packaged seed atomically. The core's rule cache is separate.
    val asset = AtomicFile(path)
    val out = asset.startWrite()
    try {
        context.assets.open("rulesets/$name.srs").use { it.copyTo(out) }
        asset.finishWrite(out)
    } catch (e: Exception) { asset.failWrite(out); throw e }
    return path.path
}

internal fun generateBuiltInConfig(s: Settings, routing: RoutingState = RoutingState(), seedPath: (String) -> String): String {
    val vpn = s.mode == "vpn"
    val inbounds = userInbounds(s.mode, s.vpnOptions)

    val direct = dnsServer(s.directDns, direct = true)
    val remote = dnsServer(s.remoteDns, direct = false)
    val servers = list(direct, remote)
    if (direct.has("domain_resolver")) servers.put(json("type" to "local", "tag" to "system-bootstrap"))
    val dnsRules = list()
    if (s.fakeIp && vpn) {
        servers.put(json("type" to "fakeip", "tag" to "fake", "inet4_range" to checkFakePrefix(s.fakeIp4, false),
            "inet6_range" to checkFakePrefix(s.fakeIp6, true)))
    }
    val dns = json("servers" to servers, "rules" to dnsRules, "final" to "remote-dns",
        "disable_cache" to !s.cache)
    if (s.dnsStrategy.isNotEmpty()) dns.put("strategy", s.dnsStrategy)

    val rules = list()
    if (s.sniff) rules.put(json("action" to "sniff"))
    if (vpn) rules.put(json("protocol" to "dns", "action" to "hijack-dns"))
    for (rule in vpnRoutingOptions(s.vpnOptions)) rules.put(rule)
    if (s.blockQuic) rules.put(json("network" to "udp", "port" to 443, "action" to "reject"))
    val ruleSets = list()
    fun builtInSet(name: String): String {
        val repo = if (name.startsWith("geoip")) "sing-geoip" else "sing-geosite"
        ruleSets.put(json("type" to "remote", "tag" to name, "format" to "binary", "initial_path" to seedPath(name),
            "url" to "https://raw.githubusercontent.com/SagerNet/$repo/rule-set/$name.srs", "update_interval" to "24h"))
        return name
    }
    if (s.blockAds) rules.put(json("rule_set" to list(builtInSet("geosite-category-ads-all")), "action" to "reject"))
    if ("google-cn" in s.presets) rules.put(json("domain" to list("googleapis.cn"), "action" to "route",
        "outbound" to SELECTED_OUTBOUND))
    for (country in listOf("cn", "ir", "ru")) {
        if ("$country-domain" in s.presets) {
            val source = if (country == "cn") "geosite-cn" else "geosite-category-$country"
            rules.put(json("rule_set" to list(builtInSet(source)), "action" to "route", "outbound" to "direct"))
        }
        if ("$country-ip" in s.presets) {
            rules.put(json("rule_set" to list(builtInSet("geoip-$country")), "action" to "route", "outbound" to "direct"))
        }
    }
    val sets = routing.sets.associateBy { it.id }
    for (asset in routing.sets) if (asset.enabled) ruleSets.put(encodeRuleSet(asset))
    for (rule in routing.rules) if (rule.enabled) encodeRouteRule(rule, sets)?.let { rules.put(it) }
    // Map DNS-relevant direct/reject rules to the matching DNS server/action.
    val dnsMatches = setOf("domain", "domain_suffix", "domain_keyword", "domain_regex", "rule_set")
    fun canMatchDNS(rule: JSONObject): Boolean {
        if (rule.optString("type") == "logical") {
            val children = rule.getJSONArray("rules")
            return (0 until children.length()).all { canMatchDNS(children.getJSONObject(it)) }
        }
        val fields = rule.keys().asSequence().toSet() - setOf("action", "outbound", "type", "_nbox_pinned_node")
        return fields.isNotEmpty() && fields.all { it in dnsMatches }
    }
    if (s.dnsRouteLink) for (index in 0 until rules.length()) {
        val rule = rules.getJSONObject(index)
        val reject = rule.optString("action") == "reject"
        val directMatch = rule.optString("outbound") == "direct" && !rule.optBoolean("_nbox_pinned_node")
        if ((reject || directMatch) && canMatchDNS(rule)) {
            val item = JSONObject(rule.toString())
            item.remove("outbound")
            item.remove("_nbox_pinned_node")
            item.put("action", if (reject) "reject" else "route")
            if (directMatch) {
                item.put("server", "direct-dns")
                if (s.directDnsStrategy.isNotBlank()) item.put("strategy", s.directDnsStrategy)
            }
            dnsRules.put(item)
        }
    }
    if (s.defaultRoute == "direct") {
        dns.put("final", "direct-dns")
        if (s.directDnsStrategy.isNotBlank()) dns.put("strategy", s.directDnsStrategy)
    }
    if (s.dnsRouteLink && s.defaultRoute == "reject") dnsRules.put(json("action" to "reject"))
    else if (s.fakeIp && vpn && s.defaultRoute != "direct")
        dnsRules.put(json("query_type" to list("A", "AAAA"), "action" to "route", "server" to "fake"))
    val experimental = json("cache_file" to json("enabled" to true, "store_fakeip" to s.fakeIp))
    if (s.clashApi) {
        require(isValidClashSecret(s.clashSecret))
        require(s.clashPort in 1..65535 && s.clashPort != s.vpnOptions.localPort)
        experimental.put("clash_api", json("external_controller" to "127.0.0.1:${s.clashPort}", "secret" to s.clashSecret))
    }
    val route = json("rules" to rules, "rule_set" to ruleSets, "final" to "direct",
        "auto_detect_interface" to vpn,
        "default_domain_resolver" to (if (s.serverDnsStrategy.isBlank()) "direct-dns"
            else json("server" to "direct-dns", "strategy" to s.serverDnsStrategy)))
    if (s.defaultRoute != "proxy") route.put("_nbox_default", s.defaultRoute)
    if (s.defaultRoute == "node") route.put("_nbox_default_node", s.defaultNode)
    return json(
        "log" to json("level" to s.logLevel.also { require(it in coreLogLevels) }),
        "inbounds" to inbounds, "outbounds" to list(json("type" to "direct", "tag" to "direct")),
        "dns" to dns,
        "route" to route,
        "experimental" to experimental
    ).toString()
}

package info.nbox

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.InetAddress

internal data class VpnOptions(
    val ipv6: Boolean = true, val stack: String = "", val mtu: Int = 0,
    val allowLan: Boolean = false, val lanSystemBypass: Boolean = false, val lanCoreBypass: Boolean = false,
    val systemProxy: Boolean = false, val metered: Boolean = false, val resolveDestination: Boolean = false,
    val appMode: String = "all", val packages: String = "", val localPort: Int = 2080,
) {
    fun toJson(): String = JSONObject()
        .put("ipv6", ipv6).put("stack", stack).put("mtu", mtu)
        .put("allowLan", allowLan).put("lanSystemBypass", lanSystemBypass).put("lanCoreBypass", lanCoreBypass)
        .put("systemProxy", systemProxy).put("metered", metered).put("resolveDestination", resolveDestination)
        .put("appMode", appMode).put("packages", packages).put("localPort", localPort).toString()

    companion object {
        fun fromJson(value: String?): VpnOptions = runCatching {
            val j = JSONObject(requireNotNull(value))
            VpnOptions(j.optBoolean("ipv6", true), j.optString("stack"),
                j.optInt("mtu"), j.optBoolean("allowLan"), j.optBoolean("lanSystemBypass"), j.optBoolean("lanCoreBypass"),
                j.optBoolean("systemProxy"), j.optBoolean("metered"), j.optBoolean("resolveDestination"),
                j.optString("appMode", "all"), j.optString("packages"), j.optInt("localPort", 2080))
        }.getOrDefault(VpnOptions())
    }
}

private const val TUN4 = "172.19.0.1/30"
private const val TUN6 = "fdfe:dcba:9876::1/126"
private val LAN4 = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16")
private val LAN6 = listOf("fc00::/7", "fe80::/10")

internal fun appPackages(value: String): List<String> {
    val packages = value.split(',', '\n').map(String::trim).filter(String::isNotEmpty).distinct()
    require(packages.size <= 4096 && packages.all { it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")) })
    return packages
}

internal fun userInbounds(mode: String, options: VpnOptions): JSONArray {
    val sharing = options.allowLan
    require(options.localPort in 1024..65535)
    fun proxy() = JSONObject().put("type", "mixed").put("tag", "local")
        .put("listen", if (sharing) "0.0.0.0" else "127.0.0.1").put("listen_port", options.localPort)
    if (mode != "vpn") return JSONArray().put(proxy())

    val addresses = if (options.ipv6) listOf(TUN4, TUN6) else listOf(TUN4)
    val tun = JSONObject().put("type", "tun").put("tag", "device").put("address", JSONArray(addresses))
        .put("auto_route", true)
    require(options.stack in setOf("", "system", "gvisor", "mixed"))
    if (options.stack.isNotEmpty()) tun.put("stack", options.stack)
    if (options.mtu != 0) {
        require(options.mtu in (if (options.ipv6) 1280 else 576)..9000)
        tun.put("mtu", options.mtu)
    }
    if (options.lanSystemBypass) {
        val ranges = (LAN4 + if (options.ipv6) LAN6 else emptyList()).map(::cidr)
        var exclusions = ranges
        for (local in addresses.map(::cidr)) exclusions = exclusions.flatMap { excludeExcept(it, local) }
        tun.put("route_exclude_address", JSONArray(exclusions.map(Cidr::render)))
    }
    val packages = appPackages(options.packages)
    when (options.appMode) {
        "include" -> { require(packages.isNotEmpty()); tun.put("include_package", JSONArray(packages)) }
        "exclude" -> { if (packages.isNotEmpty()) tun.put("exclude_package", JSONArray(packages)) }
        "all" -> Unit
        else -> error("Invalid per-app permission mode")
    }
    if (options.systemProxy) {
        tun.put("platform", JSONObject().put("http_proxy", JSONObject().put("enabled", true)
            .put("server", "127.0.0.1").put("server_port", options.localPort)))
    }
    return JSONArray().put(tun).apply { if (options.systemProxy || sharing) put(proxy()) }
}

internal fun vpnRoutingOptions(options: VpnOptions): List<JSONObject> = buildList {
    if (options.lanCoreBypass) add(JSONObject().put("ip_cidr", JSONArray(LAN4 + LAN6))
        .put("action", "route").put("outbound", "direct"))
    if (options.resolveDestination) add(JSONObject().put("action", "resolve").put("server", "remote-dns"))
}

private data class Cidr(val network: BigInteger, val length: Int, val bits: Int) {
    fun render(): String {
        val count = bits / 8
        val signed = network.toByteArray()
        val raw = ByteArray(count)
        val copied = minOf(signed.size, count)
        System.arraycopy(signed, signed.size - copied, raw, count - copied, copied)
        return requireNotNull(InetAddress.getByAddress(raw).hostAddress).substringBefore('%') + "/$length"
    }
    fun contains(other: Cidr): Boolean = bits == other.bits && length <= other.length &&
        network.shiftRight(bits - length) == other.network.shiftRight(bits - length)
    fun halves(): Pair<Cidr, Cidr> = copy(length = length + 1) to
        copy(network = network.setBit(bits - length - 1), length = length + 1)
}

private fun cidr(text: String): Cidr {
    // Called only with built-in, literal addresses, never a hostname.
    val raw = InetAddress.getByName(text.substringBefore('/')).address
    val bits = raw.size * 8
    val length = text.substringAfter('/').toInt()
    val net = BigInteger(1, raw).shiftRight(bits - length).shiftLeft(bits - length)
    return Cidr(net, length, bits)
}

private fun excludeExcept(range: Cidr, keep: Cidr): List<Cidr> {
    if (keep.contains(range)) return emptyList()
    if (!range.contains(keep)) return listOf(range)
    val (first, second) = range.halves()
    return excludeExcept(first, keep) + excludeExcept(second, keep)
}

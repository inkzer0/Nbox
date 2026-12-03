package info.nbox

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

internal data class SubscriptionInput(val bundle: JSONObject, val problems: Int)

private fun decodeBase64Text(text: String): String {
    val data = text.filterNot(Char::isWhitespace)
    require(data.length <= MAX_CONFIG_BYTES * 2)
    val bytes = runCatching { Base64.getUrlDecoder().decode(data) }
        .getOrElse { Base64.getDecoder().decode(data) }
    return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
}

private fun decodePart(s: String, plusAsSpace: Boolean = false): String =
    URLDecoder.decode(if (plusAsSpace) s else s.replace("+", "%2B"), "UTF-8")

private fun JSONObject.address(host: String, port: Int): JSONObject {
    require(host.isNotBlank() && port in 1..65535)
    return put("server", host.removePrefix("[").removeSuffix("]")).put("server_port", port)
}

private fun addPlugin(result: JSONObject, plugin: String, extra: String? = null) {
    if (plugin.isEmpty()) return
    val name = plugin.substringBefore(';').let { if (it == "simple-obfs") "obfs-local" else it }
    require(name in setOf("obfs-local", "v2ray-plugin")) { "Unsupported built-in Shadowsocks plugin" }
    result.put("plugin", name)
    val options = extra ?: plugin.substringAfter(';', "")
    if (options.isNotEmpty()) result.put("plugin_opts", options)
}

private fun shareQuery(raw: String): Map<String, String> {
    val fields = raw.split('&').filter(String::isNotBlank)
    return fields.associate { decodePart(it.substringBefore('=')) to decodePart(it.substringAfter('=', "")) }
        .also { require(it.size == fields.size) { "Duplicate share parameter" } }
}

private fun MutableMap<String, String>.alias(key: String, vararg alternatives: String) {
    if (get(key).isNullOrBlank()) alternatives.firstNotNullOfOrNull { get(it)?.takeIf(String::isNotBlank) }
        ?.let { put(key, it) }
}

private fun vmessCipher(value: String) = when (value.lowercase(java.util.Locale.ROOT)) {
    "" -> "auto"
    "chacha20-poly1305" -> "chacha20-ietf-poly1305"
    else -> value
}

private fun compatibilityTransport(value: String) = when (value.lowercase(java.util.Locale.ROOT)) {
    "", "none" -> "tcp"
    "websocket", "ws", "wss" -> "ws"
    else -> value.lowercase(java.util.Locale.ROOT)
}

private fun JSONObject.addPortHopping(raw: String?, interval: String?) {
    if (!raw.isNullOrBlank()) {
        val ranges = raw.split(',', ';').map { range ->
            val pieces = range.trim().split('-', ':').map {
                it.trim().toInt().also { port -> require(port in 1..65535) }
            }
            require(pieces.size in 1..2 && pieces.first() <= pieces.last())
            "${pieces.first()}:${pieces.last()}"
        }
        put("server_ports", JSONArray(ranges)).remove("server_port")
    }
    if (!interval.isNullOrBlank()) {
        require(interval.matches(Regex("(?:[0-9]+(?:ns|us|µs|ms|s|m|h))+|[0-9]+")))
        put("hop_interval", if (interval.all(Char::isDigit)) "${interval}s" else interval)
    }
}

private fun JSONObject.addBandwidth(value: (String) -> String?) {
    for (direction in listOf("up", "down")) {
        value(direction)?.trim()?.takeIf(String::isNotEmpty)?.let { raw ->
            val mbps = Regex("([0-9]+)\\s*(?:Mbps)?", RegexOption.IGNORE_CASE).matchEntire(raw)
            if (mbps != null) put("${direction}_mbps", mbps.groupValues[1].toInt())
            else if (optString("type") == "hysteria" && raw.matches(Regex("[0-9]+\\s*[KMGT]?[bB]ps")))
                put(direction, raw)
            else error("Unsupported bandwidth unit")
        }
    }
}

internal fun parseShare(line: String): JSONObject {
    val scheme = line.substringBefore("://").lowercase(java.util.Locale.ROOT)
    val tail = line.substringAfter("://", "")
    require(tail.isNotEmpty())
    val encodedAuthority = tail.substringBefore('#').substringBefore('?')
    val authority = encodedAuthority.removeSuffix("/")
    if (scheme == "vmess" && '@' !in authority && '?' !in tail.substringBefore('#')) {
        val data = JSONObject(runCatching { decodeBase64Text(decodePart(encodedAuthority)) }
            .getOrElse { decodeBase64Text(decodePart(authority)) })
        val host = data.getString("add")
        val item = JSONObject().address(host, data.getInt("port"))
            .put("type", "vmess").put("tag", tail.substringAfter('#', "").let(::decodePart)
                .ifBlank { data.optString("ps").ifBlank { data.optString("remarks").ifBlank { "vmess · $host" } } })
            .put("uuid", checkedUuid(data.getString("id"))).put("alter_id", data.optInt("aid", data.optInt("alterId", 0)))
            .put("security", vmessCipher(data.optString("scy")))
        val fields = data.keys().asSequence().associateWith { data.optString(it) }.toMutableMap().apply {
            alias("sni", "peer")
            alias("fp", "client-fingerprint", "fingerprint")
            alias("serviceName", "path")
            if (get("verify_cert")?.let { it == "0" || it.equals("false", true) } == true) put("insecure", "true")
        }
        val security = data.optString("tls")
        addTls(item, fields, if (enabled(security)) "tls" else security.ifBlank { "none" }.let {
            if (it == "0" || it.equals("false", true)) "none" else it
        })
        val transport = compatibilityTransport(data.optString("net"))
        require(data.optString("type") in setOf("", "none") || transport !in setOf("tcp", "raw"))
        addTransport(item, transport, fields)
        return item
    }
    if (scheme in setOf("vmess", "vless") && '@' !in authority) {
        // Legacy Shadowrocket links encode the credentials and authority as a single Base64 token.
        val decoded = runCatching { decodeBase64Text(decodePart(encodedAuthority)) }
            .getOrElse { decodeBase64Text(decodePart(authority)) }
        val credentials = decoded.substringBeforeLast('@')
        require(credentials != decoded && ':' in credentials)
        val cipher = credentials.substringBefore(':')
        val uuid = checkedUuid(credentials.substringAfter(':'))
        val endpoint = decoded.substringAfterLast('@')
        require(endpoint.none { it in "/?#@" })
        val fragmentless = tail.substringBefore('#')
        val query = shareQuery(fragmentless.substringAfter('?', "")).toMutableMap()
        val encryption = if (scheme == "vmess") vmessCipher(cipher) else cipher
        require(query["encryption"]?.let { it == encryption } != false)
        query["encryption"] = encryption
        val queryText = query.entries.joinToString("&") { (key, value) ->
            val encode = { field: String -> java.net.URLEncoder.encode(field, "UTF-8").replace("+", "%20") }
            "${encode(key)}=${encode(value)}"
        }
        val fragment = if ('#' in tail) "#" + tail.substringAfter('#') else ""
        return parseShare("$scheme://$uuid@$endpoint?$queryText$fragment")
    }
    if (scheme in setOf("wg", "wireguard")) return parseWireGuardShare(tail)
    val normalized = if (scheme == "ss" && '@' !in tail.substringBefore('#').substringBefore('?')) {
        val decoded = decodeBase64Text(tail.substringBefore('#').substringBefore('?'))
        val endpoint = decoded.substringAfterLast('@')
        require(endpoint != decoded)
        val credentials = decoded.substringBeforeLast('@')
        val split = credentials.indexOf(':')
        require(split > 0)
        val safe = Base64.getUrlEncoder().withoutPadding().encodeToString(credentials.toByteArray(Charsets.UTF_8))
        "ss://$safe@$endpoint" + tail.indexOfFirst { it == '?' || it == '#' }
            .takeIf { it >= 0 }?.let(tail::substring).orEmpty()
    } else line
    val authorityPorts = if (scheme in setOf("hy2", "hysteria2")) {
        authority.substringAfterLast('@').let { hostPort ->
            val delimiter = hostPort.lastIndexOf(':')
            hostPort.substring(delimiter + 1).takeIf {
                delimiter >= 0 && delimiter > hostPort.lastIndexOf(']') && it.any { c -> c in ",;-" } &&
                    it.matches(Regex("[0-9,;:-]+"))
            }
        }
    } else null
    val shareWithSinglePort = if (authorityPorts != null) {
        val at = normalized.indexOf(authorityPorts, normalized.indexOf('@') + 1)
        normalized.replaceRange(at, at + authorityPorts.length, "443")
    } else normalized
    val uri = URI(shareWithSinglePort.replace(" ", "%20"))
    val server = requireNotNull(uri.host)
    val userInfo = uri.rawUserInfo.orEmpty()
    val query = shareQuery(uri.rawQuery.orEmpty()).toMutableMap().apply {
        alias("sni", "peer")
        alias("fp", "client-fingerprint", "fingerprint")
    }
    val tag = uri.rawFragment?.let { decodePart(it, plusAsSpace = true) }?.trim()
        ?.takeIf(String::isNotBlank) ?: (query["remarks"] ?: query["remark"])?.takeIf(String::isNotBlank)
        ?: "$scheme · $server:${uri.port}"
    val port = if (uri.port != -1) uri.port else when (scheme) {
        "hysteria2", "hy2", "hysteria", "hy", "trojan", "anytls", "https" -> 443
        "http" -> 80
        else -> uri.port
    }
    val item = JSONObject().put("tag", tag).address(server, port)
    return when (scheme) {
        "ss" -> {
            val split = userInfo.indexOf(':')
            val credentials = if (split >= 0) decodePart(userInfo.substring(0, split)) to decodePart(userInfo.substring(split + 1))
            else decodeBase64Text(decodePart(userInfo)).let { it.substringBefore(':') to it.substringAfter(':', "") }
            require(credentials.first.isNotEmpty() && credentials.second.isNotEmpty())
            item.put("type", "shadowsocks").put("method", credentials.first).put("password", credentials.second)
            addPlugin(item, query["plugin"].orEmpty())
            item
        }
        "socks", "socks5", "socks4", "socks4a", "http", "https" -> {
            val tls = scheme == "https"
            require(uri.rawPath in setOf("", "/") && (tls || query.isEmpty()))
            val http = scheme in setOf("http", "https")
            // A bare website URL is not enough to distinguish an HTTP proxy from a link to a subscription.
            if (http) require(userInfo.isNotEmpty() || uri.port != -1 || uri.rawFragment != null)
            item.put("type", if (http) "http" else "socks")
            if (!http) item.put("version", when (scheme) { "socks4" -> "4"; "socks4a" -> "4a"; else -> "5" })
            if (userInfo.isNotEmpty()) {
                val auth = if (scheme == "socks" && ':' !in userInfo) decodeBase64Text(decodePart(userInfo))
                    .also { require(':' in it) } else userInfo
                val decodeUser = scheme != "socks" || ':' in userInfo
                val username = auth.substringBefore(':')
                val password = auth.substringAfter(':', "")
                item.put("username", if (decodeUser) decodePart(username) else username)
                    .put("password", if (decodeUser) decodePart(password) else password)
            }
            if (tls) addTls(item, query, "tls")
            item
        }
        "vless", "vmess", "trojan" -> {
            item.put("type", scheme)
            if (scheme == "trojan") item.put("password", decodePart(userInfo).also { require(it.isNotBlank()) })
            else item.put("uuid", checkedUuid(decodePart(userInfo)))
            if (scheme == "vmess") item.put("security", vmessCipher(query["encryption"].orEmpty()))
            if (scheme == "vless") {
                require(query["encryption"].orEmpty() in setOf("", "none")) { "VLESS encryption option is not supported by the pin" }
                val flow = query["flow"]?.takeIf(String::isNotBlank) ?: when (query["xtls"]) {
                    null, "", "0" -> null
                    "2" -> "xtls-rprx-vision"
                    else -> error("Unsupported legacy VLESS flow")
                }
                flow?.let { item.put("flow", it) }
            }
            (query["packetEncoding"] ?: query["packet-encoding"])?.takeIf(String::isNotBlank)?.let {
                item.put("packet_encoding", it)
            }
            require(query["headerType"].orEmpty() in setOf("", "none"))
            query.alias("host", "obfsParam")
            query.alias("serviceName", "grpc-service-name")
            if (query["verify_cert"]?.let { it == "0" || it.equals("false", true) } == true) query["insecure"] = "true"
            val security = query["security"] ?: if (!query["pbk"].isNullOrBlank()) "reality" else if (scheme == "trojan" || enabled(query["tls"]) ||
                query["tls"] == "tls" || query["obfs"] == "wss" || query["xtls"] == "2") "tls" else "none"
            addTls(item, query, security)
            addTransport(item, compatibilityTransport(query["type"] ?: query["net"] ?: query["obfs"].orEmpty()), query)
            item
        }
        "hysteria2", "hy2" -> {
            require(query["pinSHA256"].isNullOrBlank()) { "Certificate pin cannot be dropped" }
            item.put("type", "hysteria2").put("password", decodePart(userInfo).also { require(it.isNotBlank()) })
            item.addPortHopping(query["mport"] ?: authorityPorts, query["hop-interval"] ?: query["hop_interval"])
            item.addBandwidth { query["${it}mbps"] }
            query["obfs"]?.takeIf { it.isNotBlank() && it != "none" }?.let {
                require(it in setOf("salamander", "gecko"))
                val password = query["obfs-password"].orEmpty()
                require(password.isNotEmpty())
                item.put("obfs", JSONObject().put("type", it).put("password", password))
            }
            addTls(item, query, "tls")
            item
        }
        "hysteria", "hy" -> {
            require(query["protocol"].orEmpty() in setOf("", "udp"))
            require(query["obfs"].orEmpty() in setOf("", "none", "xplus"))
            require(query["obfs"] != "xplus" || !query["obfsParam"].isNullOrBlank())
            require(query["pinSHA256"].isNullOrBlank())
            item.put("type", "hysteria")
            (query["auth"] ?: userInfo.takeIf(String::isNotEmpty)?.let { decodePart(it) })
                ?.takeIf(String::isNotBlank)?.let { item.put("auth_str", it) }
            query["obfsParam"]?.takeIf(String::isNotBlank)?.let { item.put("obfs", it) }
            item.addBandwidth { query["${it}mbps"] }
            item.addPortHopping(query["mport"], query["hop-interval"] ?: query["hop_interval"])
            addTls(item, query, "tls")
            item
        }
        "tuic" -> {
            require(':' in userInfo)
            item.put("type", "tuic").put("uuid", checkedUuid(decodePart(userInfo.substringBefore(':'))))
                .put("password", decodePart(userInfo.substringAfter(':')))
            query["congestion_control"]?.let { item.put("congestion_control", it) }
            query["udp_relay_mode"]?.let { item.put("udp_relay_mode", it) }
            addTls(item, query, "tls")
            item
        }
        "anytls" -> {
            item.put("type", "anytls").put("password", decodePart(userInfo).also { require(it.isNotBlank()) })
            addTls(item, query, "tls")
            item
        }
        else -> error("Unsupported share protocol")
    }
}

private fun checkedUuid(text: String): String {
    val parsed = java.util.UUID.fromString(text)
    require(parsed.toString().equals(text, ignoreCase = true))
    return parsed.toString()
}

private fun enabled(input: String?) = input == "1" || input.equals("true", ignoreCase = true)

private fun addTls(item: JSONObject, query: Map<String, String>, security: String) {
    when (security.lowercase(java.util.Locale.ROOT)) {
        "", "none" -> return
        "tls", "reality" -> Unit
        else -> error("Unsupported TLS mode")
    }
    val tls = JSONObject().put("enabled", true)
    (query["sni"] ?: query["peer"])?.takeIf(String::isNotBlank)?.let { tls.put("server_name", it) }
    query["alpn"]?.split(',')?.map(String::trim)?.filter(String::isNotEmpty)?.takeIf { it.isNotEmpty() }
        ?.let { tls.put("alpn", JSONArray(it)) }
    if (enabled(query["insecure"] ?: query["allowInsecure"] ?: query["allow_insecure"])) tls.put("insecure", true)
    if (enabled(query["disable_sni"])) tls.put("disable_sni", true)
    query["fp"]?.takeIf(String::isNotBlank)?.let {
        tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it))
    }
    if (security.equals("reality", ignoreCase = true)) {
        val key = query["pbk"].orEmpty()
        require(key.isNotEmpty())
        tls.put("reality", JSONObject().put("enabled", true).put("public_key", key)
            .put("short_id", query["sid"].orEmpty()))
    }
    item.put("tls", tls)
}

private fun addTransport(item: JSONObject, kind: String, query: Map<String, String>) {
    val transport = JSONObject()
    val path = query["path"].orEmpty()
    val host = query["host"].orEmpty()
    when (kind) {
        "", "tcp", "raw" -> return
        "ws" -> {
            transport.put("type", "ws")
            val explicit = query["ed"]
            val inline = path.substringAfter("?ed=", "").takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
            val early = explicit ?: inline
            if (path.isNotEmpty()) transport.put("path", if (inline == null) path else path.substringBefore("?ed="))
            if (host.isNotEmpty()) transport.put("headers", JSONObject().put("Host", host))
            if (early != null) transport.put("max_early_data", early.toInt().also { require(it >= 0) })
            (query["eh"] ?: if (inline != null) "Sec-WebSocket-Protocol" else null)
                ?.takeIf(String::isNotBlank)?.let { transport.put("early_data_header_name", it) }
        }
        "h2", "http" -> {
            transport.put("type", "http")
            if (path.isNotEmpty()) transport.put("path", path)
            if (host.isNotEmpty()) transport.put("host", JSONArray(host.split(',', '|').map(String::trim)))
        }
        "httpupgrade" -> {
            transport.put("type", "httpupgrade")
            if (path.isNotEmpty()) transport.put("path", path)
            if (host.isNotEmpty()) transport.put("host", host)
        }
        "grpc" -> {
            require(query["mode"].orEmpty() in setOf("", "gun"))
            transport.put("type", "grpc")
            query["serviceName"]?.takeIf(String::isNotBlank)?.let { transport.put("service_name", it) }
        }
        "quic" -> transport.put("type", "quic")
        else -> error("Unsupported transport")
    }
    item.put("transport", transport)
}


private fun wireGuardField(key: String) =
    key.lowercase(java.util.Locale.ROOT).replace("-", "").replace("_", "")

private fun wireGuardFields(data: Map<*, *>): Map<String, String> = buildMap {
    val known = setOf("address", "ip", "ipv6", "ipcidr", "ipv6cidr", "server", "port", "privatekey",
        "publickey", "presharedkey", "allowedips", "persistentkeepaliveinterval", "persistentkeepalive",
        "reserved", "mtu", "system", "amneziawg")
    for ((key, value) in data) {
        val field = wireGuardField(key as? String ?: continue)
        if (field !in known || value == null) continue
        val encoded = if (value is List<*>) value.joinToString(",") { it as? String ?: error("Invalid WireGuard scalar") }
            else value as? String ?: error("Invalid WireGuard scalar")
        require(put(field, encoded) == null) { "Duplicate WireGuard field" }
    }
}

private fun csv(text: String?) = text.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)

private fun wireGuardFromFields(tag: String, fields: Map<String, String>, peers: List<Map<String, String>>): JSONObject {
    fun readAddress(raw: String, cidr: String? = null): String {
        val address = raw.substringBefore('/').removeSurrounding("[", "]")
        val v6 = ':' in address
        require(if (v6) address.matches(Regex("[a-fA-F0-9:.]+")) else address.matches(Regex("[0-9.]+")))
        val max = if (v6) 128 else 32
        val size = (cidr ?: raw.substringAfter('/', max.toString())).toInt()
        require(size in 0..max)
        return "$address/$size"
    }
    val local = (csv(fields["address"]) + csv(fields["ip"]) + csv(fields["ipv6"])).map {
        readAddress(it, fields[if (':' in it) "ipv6cidr" else "ipcidr"])
    }.distinct()
    require(local.isNotEmpty())
    require(!enabled(fields["system"]) && !enabled(fields["amneziawg"])) { "Unsupported WireGuard mode" }
    val result = JSONObject().put("type", "wireguard").put("tag", tag)
        .put("private_key", fields.getValue("privatekey").also { require(it.isNotBlank()) })
        .put("address", JSONArray(local))
    fields["mtu"]?.let { result.put("mtu", it.toInt().also { mtu -> require(mtu in 1..65535) }) }
    val routes = listOf("0.0.0.0/0") + if (local.any { ':' in it }) listOf("::/0") else emptyList()
    val mapped = peers.ifEmpty { listOf(emptyMap()) }.map { peer ->
        fun value(vararg keys: String) = keys.firstNotNullOfOrNull { peer[it] } ?: keys.firstNotNullOfOrNull { fields[it] }
        val server = requireNotNull(value("server")).removeSurrounding("[", "]")
        val port = value("port")?.toInt() ?: 51820
        require(server.isNotBlank() && port in 1..65535)
        val cfg = JSONObject().put("address", server).put("port", port)
            .put("public_key", requireNotNull(value("publickey")).also { require(it.isNotBlank()) })
            .put("allowed_ips", JSONArray(csv(value("allowedips")).ifEmpty { routes }))
        value("presharedkey")?.takeIf(String::isNotBlank)?.let { cfg.put("pre_shared_key", it) }
        value("persistentkeepaliveinterval", "persistentkeepalive")?.let {
            cfg.put("persistent_keepalive_interval", it.toInt().also { seconds -> require(seconds in 0..65535) })
        }
        value("reserved")?.let {
            val parts = csv(it).map(String::toInt)
            require(parts.size == 3 && parts.all { part -> part in 0..255 })
            cfg.put("reserved", JSONArray(parts))
        }
        cfg
    }
    return result.put("peers", JSONArray(mapped))
}

private fun parseWireGuardShare(tail: String): JSONObject {
    val authority = tail.substringBefore('#').substringBefore('?').removeSuffix("/")
    val serverPart = authority.substringAfterLast('@')
    val remote = URI("udp://$serverPart")
    require(remote.rawUserInfo == null && remote.rawPath.isNullOrEmpty())
    val fields = shareQuery(tail.substringBefore('#').substringAfter('?', "")).entries
        .fold(linkedMapOf<String, String>()) { result, (key, value) ->
            require(result.put(wireGuardField(key), value) == null)
            result
        }
    fields.putIfAbsent("privatekey", decodePart(authority.substringBeforeLast('@', "")))
    val host = requireNotNull(remote.host)
    fields["server"] = host
    if (remote.port != -1) fields["port"] = remote.port.toString()
    val tag = decodePart(tail.substringAfter('#', "")).ifBlank { "WireGuard · $host:${fields["port"] ?: "51820"}" }
    return wireGuardFromFields(tag, fields, emptyList())
}

private fun parseWireGuard(text: String): JSONObject {
    val blocks = mutableListOf<Pair<String, MutableMap<String, String>>>()
    for (line in text.lineSequence()) {
        val value = line.substringBefore('#').substringBefore(';').trim()
        if (value.isEmpty()) continue
        if (value.startsWith('[') && value.endsWith(']')) {
            blocks += value.substring(1, value.length - 1).lowercase(java.util.Locale.ROOT) to linkedMapOf()
        } else {
            val key = value.substringBefore('=').trim().lowercase(java.util.Locale.ROOT)
            require('=' in value && key.isNotEmpty())
            val fields = blocks.last().second
            val next = value.substringAfter('=').trim()
            if (key in setOf("address", "allowedips") && key in fields)
                fields[key] = fields.getValue(key) + "," + next
            else fields[key] = next
        }
    }
    val interfaces = blocks.filter { it.first == "interface" }
    require(interfaces.size == 1 && blocks.all { it.first in setOf("interface", "peer") })
    val values = interfaces.single().second
    fun valuesList(text: String) = JSONArray(text.split(',').map(String::trim).filter(String::isNotEmpty))
    val output = JSONObject().put("type", "wireguard").put("tag", "WireGuard")
        .put("address", valuesList(values.getValue("address"))).put("private_key", values.getValue("privatekey"))
    values["mtu"]?.let { output.put("mtu", it.toInt()) }
    values["listenport"]?.let { output.put("listen_port", it.toInt()) }
    val peers = blocks.filter { it.first == "peer" }.map { (_, peer) ->
        val cfg = JSONObject().put("public_key", peer.getValue("publickey"))
            .put("allowed_ips", valuesList(peer.getValue("allowedips")))
        peer["endpoint"]?.let {
            val remote = URI("udp://$it")
            require(remote.port in 1..65535 && remote.host != null)
            cfg.put("address", remote.host.removePrefix("[").removeSuffix("]")).put("port", remote.port)
        }
        peer["presharedkey"]?.let { cfg.put("pre_shared_key", it) }
        peer["persistentkeepalive"]?.let { cfg.put("persistent_keepalive_interval", it.toInt()) }
        cfg
    }
    require(peers.isNotEmpty())
    return output.put("peers", JSONArray(peers))
}

private fun clashProxy(data: Map<*, *>): JSONObject {
    fun value(field: String) = data[field]?.toString().orEmpty()
    fun map(field: String) = data[field] as? Map<*, *> ?: emptyMap<Any, Any>()
    fun required(field: String) = value(field).also { require(it.isNotEmpty()) }
    val type = required("type")
    if (type == "wireguard") {
        val peers = (data["peers"] as? List<*>)?.map { wireGuardFields(it as? Map<*, *> ?: error("Invalid WireGuard peer")) }
        return wireGuardFromFields(required("name"), wireGuardFields(data), peers.orEmpty())
    }
    val out = JSONObject().put("tag", required("name")).address(required("server"), required("port").toInt())
    val reality = map("reality-opts")
    val tls = mapOf("sni" to (value("servername").ifBlank { value("sni") }),
        "fp" to value("client-fingerprint"), "allowInsecure" to value("skip-cert-verify"),
        "alpn" to ((data["alpn"] as? List<*>)?.joinToString(",") ?: value("alpn")),
        "pbk" to reality["public-key"]?.toString().orEmpty(),
        "sid" to (reality["short-id"]?.let { require(it is String); it } ?: ""))
    val transport = value("network").ifBlank { "tcp" }
    when (type) {
        "ss" -> {
            out.put("type", "shadowsocks").put("method", required("cipher")).put("password", required("password"))
            val plugin = value("plugin")
            if (plugin.isNotEmpty()) {
                val opts = map("plugin-opts").entries.joinToString(";") { (key, value) ->
                    val mapped = when {
                        plugin in setOf("obfs", "obfs-local") && key == "mode" -> "obfs"
                        plugin in setOf("obfs", "obfs-local") && key == "host" -> "obfs-host"
                        else -> key.toString()
                    }
                    "$mapped=$value"
                }
                addPlugin(out, if (plugin == "obfs") "obfs-local" else plugin, opts)
            }
        }
        "vmess", "vless", "trojan" -> {
            out.put("type", type)
            if (type == "trojan") out.put("password", required("password"))
            else out.put("uuid", checkedUuid(required("uuid")))
            if (type == "vmess") out.put("alter_id", value("alterId").toIntOrNull() ?: 0)
                .put("security", value("cipher").ifBlank { "auto" })
            if (type == "vless") {
                require(value("encryption") in setOf("", "none"))
                value("flow").takeIf(String::isNotBlank)?.let { out.put("flow", it) }
            }
            value("packet-encoding").takeIf(String::isNotBlank)?.let { out.put("packet_encoding", it) }
            val opts = when (transport) {
                "ws" -> map("ws-opts")
                "h2" -> map("h2-opts")
                "http" -> map("http-opts")
                "httpupgrade" -> map("http-upgrade-opts")
                "grpc" -> map("grpc-opts")
                else -> emptyMap<Any, Any>()
            }
            val header = opts["headers"] as? Map<*, *> ?: emptyMap<Any, Any>()
            fun scalar(x: Any?): String = if (x is List<*>) x.joinToString(",") else x?.toString().orEmpty()
            addTransport(out, transport, mapOf(
                "path" to scalar(opts["path"]), "host" to scalar(header["Host"] ?: header["host"] ?: opts["host"]),
                "ed" to scalar(opts["max-early-data"]), "eh" to scalar(opts["early-data-header-name"]),
                "serviceName" to scalar(opts["grpc-service-name"])
            ).filterValues(String::isNotEmpty))
            addTls(out, tls, if (reality.isNotEmpty()) "reality" else if (type == "trojan" || enabled(value("tls"))) "tls" else "none")
        }
        "http", "socks5" -> {
            out.put("type", if (type == "http") "http" else "socks")
            if (type == "socks5") out.put("version", "5")
            for (field in listOf("username", "password")) value(field).takeIf(String::isNotBlank)?.let { out.put(field, it) }
            if (enabled(value("tls"))) {
                require(type == "http") { "SOCKS-over-TLS is not supported by the core" }
                addTls(out, tls, "tls")
            }
        }
        "ssh" -> {
            require(value("private-key-path").isBlank() && value("private-key").isBlank())
            out.put("type", "ssh").put("user", value("username").ifBlank { required("user") })
                .put("password", required("password"))
            (data["host-key"] as? List<*>)?.let { out.put("host_key", JSONArray(it)) }
                ?: value("host-key").takeIf(String::isNotBlank)?.let { out.put("host_key", JSONArray(listOf(it))) }
        }
        "hysteria" -> {
            require(value("protocol") in setOf("", "udp"))
            require(value("fingerprint").isBlank() && value("ca").isBlank() && value("ca-str").isBlank())
            out.put("type", "hysteria")
            value("auth-str").ifBlank { value("auth_str") }.takeIf(String::isNotBlank)?.let { out.put("auth_str", it) }
            value("auth").takeIf(String::isNotBlank)?.let { out.put("auth", it) }
            value("obfs").takeIf(String::isNotBlank)?.let { out.put("obfs", it) }
            out.addBandwidth { value(it) }
            out.addPortHopping(value("ports"), value("hop-interval"))
            addTls(out, tls, "tls")
        }
        "anytls", "hysteria2", "tuic" -> {
            out.put("type", type).put("password", required("password"))
            if (type == "tuic") {
                out.put("uuid", checkedUuid(required("uuid")))
                value("congestion-controller").takeIf(String::isNotBlank)?.let { out.put("congestion_control", it) }
                value("udp-relay-mode").takeIf(String::isNotBlank)?.let { out.put("udp_relay_mode", it) }
            }
            if (type == "hysteria2") {
                require(value("fingerprint").isBlank() && value("ca").isBlank() && value("ca-str").isBlank())
                out.addPortHopping(value("ports"), value("hop-interval"))
                out.addBandwidth { value(it) }
                value("obfs").takeIf { it.isNotBlank() && it != "none" }?.let {
                    require(it in setOf("salamander", "gecko"))
                    require(value("obfs-min-packet-size").isBlank() && value("obfs-max-packet-size").isBlank())
                    out.put("obfs", JSONObject().put("type", it).put("password", required("obfs-password")))
                }
            }
            addTls(out, tls, "tls")
        }
        else -> error("Unsupported Clash proxy type")
    }
    if (value("udp") == "false" && type in setOf("ss", "vless", "vmess", "trojan")) out.put("network", "tcp")
    return out
}


private val policyProtocols = setOf("ss", "shadowsocks", "vmess", "vless", "trojan", "anytls",
    "hysteria2", "tuic", "http", "https", "socks5", "ssh")

private fun configRows(text: String): Sequence<String> = sequence {
    var section: String? = null
    for (raw in text.lineSequence()) {
        val row = raw.trim()
        if (row.isEmpty() || row.startsWith("#") || row.startsWith(";") || row.startsWith("//")) continue
        if (row.startsWith("[") && row.endsWith("]")) {
            section = row.substring(1, row.length - 1).trim().lowercase(java.util.Locale.ROOT)
            continue
        }
        if (section == null || section in setOf("proxy", "server_local")) yield(row)
    }
}

private fun splitLoonFields(input: String): List<String> {
    val pieces = mutableListOf<String>()
    val brackets = java.util.ArrayDeque<Char>()
    var quote: Char? = null
    var escaped = false
    var start = 0
    for ((index, ch) in input.withIndex()) {
        when {
            escaped -> escaped = false
            quote != null -> if (ch == quote) quote = null else if (ch == '\\') escaped = true
            ch == '"' || ch == '\'' -> quote = ch
            ch == '[' -> brackets.push(']')
            ch == '{' -> brackets.push('}')
            ch == ']' || ch == '}' -> require(brackets.poll() == ch)
            ch == ',' && brackets.isEmpty() -> { pieces += input.substring(start, index).trim(); start = index + 1 }
        }
    }
    require(quote == null && brackets.isEmpty())
    pieces += input.substring(start).trim()
    return pieces
}

private fun parseLoonWireGuard(tag: String, text: String): JSONObject {
    fun properties(input: String): MutableMap<String, String> = linkedMapOf<String, String>().apply {
        for (part in splitLoonFields(input)) {
            require('=' in part)
            val key = wireGuardField(part.substringBefore('=').trim())
            val value = part.substringAfter('=').trim()
            require(put(key, value.removeSurrounding("\"", "\"").removeSurrounding("'", "'")) == null)
        }
    }
    val fields = properties(text).apply {
        remove("interfaceip")?.let { put("ip", it) }
        remove("interfaceipv6")?.let { put("ipv6", it) }
        remove("keepalive")?.let { put("persistentkeepalive", it) }
    }
    val list = fields.remove("peers").orEmpty()
    require(list.startsWith('[') && list.endsWith(']')) { "Standalone Surge WireGuard section references are not node definitions" }
    val peers = splitLoonFields(list.substring(1, list.length - 1)).map { record ->
        require(record.startsWith('{') && record.endsWith('}'))
        properties(record.substring(1, record.length - 1)).apply {
            val endpoint = URI("udp://${getValue("endpoint")}")
            require(endpoint.port in 1..65535 && endpoint.rawUserInfo == null && endpoint.rawPath.isNullOrEmpty())
            put("server", requireNotNull(endpoint.host))
            put("port", endpoint.port.toString())
            get("reserved")?.let { put("reserved", it.removeSurrounding("[", "]")) }
        }
    }
    return wireGuardFromFields(tag, fields, peers)
}

private fun splitFields(input: String): List<String> {
    val fields = mutableListOf<String>()
    val part = StringBuilder()
    var quote: Char? = null
    var escaped = false
    for (ch in input) {
        when {
            escaped -> { part.append(ch); escaped = false }
            quote != null && ch == '\\' -> escaped = true
            quote != null && ch == quote -> quote = null
            quote != null -> part.append(ch)
            ch == '"' || ch == '\'' -> quote = ch
            ch == ',' -> { fields.add(part.toString().trim()); part.setLength(0) }
            else -> part.append(ch)
        }
    }
    require(quote == null && !escaped)
    fields.add(part.toString().trim())
    return fields
}

/** Accept defined proxy rows only. Other sections never affect Nbox routing or DNS. */
private fun parsePolicyLine(line: String): JSONObject {
    val split = line.indexOf('=')
    require(split > 0)
    val lhs = line.substring(0, split).trim()
    val rhs = line.substring(split + 1).trim()
    if (rhs.substringBefore(',').trim().equals("wireguard", ignoreCase = true))
        return parseLoonWireGuard(lhs, rhs.substringAfter(',', ""))
    val rest = splitFields(rhs)
    val leftProtocol = lhs.lowercase(java.util.Locale.ROOT)
    val rightProtocol = rest.firstOrNull()?.lowercase(java.util.Locale.ROOT)
    val qx = leftProtocol in policyProtocols && rightProtocol !in policyProtocols
    val kind: String = if (qx) leftProtocol else requireNotNull(rightProtocol)
    require(kind in policyProtocols)
    val positionalCount = if (qx) 1 else 3
    require(rest.size >= positionalCount)
    val endpoint = if (qx) URI("tcp://${rest[0]}") else null
    val host = if (qx) requireNotNull(endpoint?.host) else rest[1]
    val port = if (qx) requireNotNull(endpoint).port else rest[2].toInt()
    val remainder = rest.drop(positionalCount)
    val noKeys = remainder.takeWhile { '=' !in it }
    val fields = remainder.drop(noKeys.size).associate {
        require('=' in it)
        it.substringBefore('=').trim().lowercase(java.util.Locale.ROOT) to it.substringAfter('=').trim()
    }
    fun f(vararg options: String): String = options.firstNotNullOfOrNull { fields[it]?.takeIf(String::isNotEmpty) }.orEmpty()
    val name = if (qx) f("tag").ifEmpty { "$kind · $host:$port" } else lhs
    val item = JSONObject().put("tag", name).address(host, port)
    val obfs = f("obfs").lowercase(java.util.Locale.ROOT)
    val nativeType = when (kind) {
        "ss", "shadowsocks" -> "shadowsocks"
        "https" -> "http"
        "socks5" -> "socks"
        else -> kind
    }
    item.put("type", nativeType)
    if (nativeType == "shadowsocks") {
        require(f("ssr-protocol").isBlank())
        val method = f("encrypt-method", "method", "cipher").ifEmpty { noKeys.getOrNull(0).orEmpty() }
        val secret = f("password").ifEmpty { noKeys.getOrNull(1).orEmpty() }
        require(method.isNotBlank() && secret.isNotBlank())
        item.put("method", method).put("password", secret)
        val mode = obfs.ifEmpty { noKeys.getOrNull(2).orEmpty() }.lowercase(java.util.Locale.ROOT)
        val obfsHost = f("obfs-host").ifEmpty { noKeys.getOrNull(3).orEmpty() }
        when (mode) {
            "", "none" -> Unit
            "http", "tls" -> addPlugin(item, "obfs-local", "obfs=$mode" + if (obfsHost.isNotEmpty()) ";obfs-host=$obfsHost" else "")
            "ws", "wss" -> {
                val path = f("obfs-uri", "path").ifEmpty { "/" }
                require(!path.any { it == ';' || it == '\n' } && !obfsHost.contains(';'))
                addPlugin(item, "v2ray-plugin", "mode=websocket;path=$path" +
                    (if (obfsHost.isNotEmpty()) ";host=$obfsHost" else "") + (if (mode == "wss") ";tls" else ""))
            }
            else -> error("Unsupported Shadowsocks obfuscation")
        }
    } else {
        if (nativeType == "vmess" || nativeType == "vless") {
            val identity = f("uuid", "username", "password").ifEmpty {
                noKeys.getOrNull(if (nativeType == "vmess" && noKeys.size > 1) 1 else 0).orEmpty()
            }
            item.put("uuid", checkedUuid(identity))
            if (nativeType == "vmess") item.put("security", f("cipher", "method").ifEmpty { "auto" })
                .put("alter_id", f("alter-id", "alterid").toIntOrNull() ?: 0)
            if (nativeType == "vless") {
                require(f("encryption") in setOf("", "none"))
                f("flow").takeIf(String::isNotBlank)?.let { item.put("flow", it) }
            }
        } else if (nativeType in setOf("trojan", "anytls", "tuic", "hysteria2")) {
            val secret = f("password", "token").ifEmpty { noKeys.firstOrNull().orEmpty() }
            require(secret.isNotBlank())
            item.put("password", secret)
            if (nativeType == "tuic") item.put("uuid", checkedUuid(f("uuid", "username")))
            if (nativeType == "hysteria2") {
                require(f("pin-sha256", "tls-cert-sha256").isEmpty())
                item.addPortHopping(f("port-hopping", "ports"), f("hop-interval", "port-hopping-interval"))
                item.addBandwidth { f(it, "${it}mbps") }
                if (obfs !in setOf("", "none")) {
                    require(obfs in setOf("salamander", "gecko"))
                    item.put("obfs", JSONObject().put("type", obfs)
                        .put("password", f("obfs-password").also { require(it.isNotEmpty()) }))
                }
            }
        } else if (nativeType == "ssh") {
            require(f("private-key", "private-key-path", "private-key-file").isBlank())
            item.put("user", f("username", "user").ifBlank { noKeys.firstOrNull().orEmpty() }.also { require(it.isNotBlank()) })
                .put("password", f("password").ifBlank { noKeys.getOrNull(1).orEmpty() }.also { require(it.isNotBlank()) })
            f("host-key").takeIf(String::isNotBlank)?.let { item.put("host_key", JSONArray(listOf(it))) }
        } else {
            if (nativeType == "socks") item.put("version", "5")
            f("username", "user").ifEmpty { noKeys.firstOrNull().orEmpty() }
                .takeIf(String::isNotBlank)?.let { item.put("username", it) }
            f("password").ifEmpty { noKeys.getOrNull(1).orEmpty() }
                .takeIf(String::isNotBlank)?.let { item.put("password", it) }
        }

        val realityKey = f("reality-base64-pubkey", "reality-public-key", "public-key")
        val tls = realityKey.isNotEmpty() || enabled(f("tls", "over-tls")) || obfs == "wss" ||
            kind in setOf("https", "trojan", "anytls", "hysteria2", "tuic")
        // Quantumult X calls its setting tls-verification, the inverse of skip-cert-verify.
        val insecure = f("tls-verification") == "false" || enabled(f("skip-cert-verify"))
        require(!tls || nativeType !in setOf("socks", "ssh")) { "Unsupported TLS encapsulation" }
        if (tls) addTls(item, mapOf("sni" to f("sni", "tls-host", "servername"), "alpn" to f("alpn"),
            "fp" to f("client-fingerprint", "tls-fingerprint"), "allowInsecure" to insecure.toString(),
            "pbk" to realityKey, "sid" to f("reality-hex-shortid", "reality-short-id", "short-id")),
            if (realityKey.isNotEmpty()) "reality" else "tls")
        if (nativeType in setOf("vmess", "vless", "trojan")) {
            val forced = when {
                enabled(f("ws")) || obfs in setOf("ws", "wss") -> "ws"
                else -> f("transport", "network").lowercase(java.util.Locale.ROOT).ifEmpty { "tcp" }
            }
            addTransport(item, forced, buildMap {
                put("host", f("ws-host", "obfs-host", "host"))
                put("path", f("ws-path", "obfs-uri", "path"))
                put("serviceName", f("grpc-service-name", "service-name"))
            })
        }
    }
    return item
}

private fun ssdAsSip008(text: String): String {
    val raw = JSONObject(decodeBase64Text(text.substringAfter("://")))
    val nodes = JSONArray()
    val servers = raw.getJSONArray("servers")
    for (i in 0 until servers.length()) {
        val row = servers.optJSONObject(i)
        if (row == null) { nodes.put(JSONObject.NULL); continue }
        nodes.put(JSONObject().put("server", row.optString("server"))
            .put("server_port", row.optInt("port", raw.optInt("port")))
            .put("method", row.optString("encryption", raw.optString("encryption")))
            .put("password", row.optString("password", raw.optString("password")))
            .put("plugin", row.optString("plugin", raw.optString("plugin")))
            .put("plugin_opts", row.optString("plugin_options", raw.optString("plugin_options")))
            .put("remarks", row.optString("remarks")))
    }
    return JSONObject().put("servers", nodes).toString()
}


private fun subscriptionYaml(text: String): Any? {
    val options = org.yaml.snakeyaml.LoaderOptions().apply {
        maxAliasesForCollections = 25
        nestingDepthLimit = 30
        codePointLimit = MAX_CONFIG_BYTES
        isAllowDuplicateKeys = false
    }
    // These fields are converted explicitly below. Keep YAML scalar spellings
    // such as 000041 and numeric passwords, while retaining the resolver's merge key.
    val dumper = org.yaml.snakeyaml.DumperOptions()
    val resolver = object : org.yaml.snakeyaml.resolver.Resolver() {
        override fun resolve(kind: org.yaml.snakeyaml.nodes.NodeId, value: String?, implicit: Boolean): org.yaml.snakeyaml.nodes.Tag {
            val standard = super.resolve(kind, value, implicit)
            return if (kind == org.yaml.snakeyaml.nodes.NodeId.scalar && standard != org.yaml.snakeyaml.nodes.Tag.MERGE)
                org.yaml.snakeyaml.nodes.Tag.STR else standard
        }
    }
    return org.yaml.snakeyaml.Yaml(org.yaml.snakeyaml.constructor.SafeConstructor(options),
        org.yaml.snakeyaml.representer.Representer(dumper), dumper, options, resolver).load<Any?>(text)
}

private val htmlResponse = Regex("""(?is)^\s*<(?:!doctype\s+html|html\b|head\b|body\b|\?xml\b|title\b|!--)""")
private val wireGuardHeader = Regex("""(?i)^\[interface]$""")
private val proxySection = Regex("""(?im)^\s*\[(?:proxy|server_local)]\s*$""")
private val proxyYamlKey = Regex("""(?m)^(?:proxies|"proxies"|'proxies')\s*:""")
private val sharePrefix = Regex("""^[A-Za-z][A-Za-z0-9+.-]*://""")

internal fun parseSubscriptionInput(source: String): SubscriptionInput {
    val input = source.removePrefix("\uFEFF").trim()
    require(input.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES && input.isNotBlank())
    fun isWireGuard(text: String) = text.lineSequence().map(String::trim)
        .firstOrNull { it.isNotEmpty() && !it.startsWith('#') && !it.startsWith(';') }
        ?.matches(wireGuardHeader) == true
    require(!htmlResponse.containsMatchIn(input)) { "Subscription response is HTML/XML" }
    // Try Base64 only for a complete encoded envelope. Plain mixed-format text is handled row by row.
    val base64Envelope = input.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "+/=_-" || it.isWhitespace() }
    val decoded = if (base64Envelope) runCatching { decodeBase64Text(input).trim().removePrefix("\uFEFF").trim() }
        .getOrDefault(input) else input
    require(!htmlResponse.containsMatchIn(decoded)) { "Subscription response is HTML/XML" }
    val text = if (decoded.startsWith("ssd://", ignoreCase = true)) ssdAsSip008(decoded) else decoded
    require(text.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES)
    val usedTags = mutableSetOf<String>()
    var failures = 0
    val native = JSONObject()
    val outs = JSONArray()
    val endpoints = JSONArray()
    val document = text.takeIf { it.startsWith('{') }?.let {
        // JSONObject alone accepts trailing input and can silently keep just the first record.
        runCatching {
            val reader = org.json.JSONTokener(it)
            (reader.nextValue() as JSONObject).also { require(reader.nextClean() == '\u0000') }
        }.getOrNull()
    }
    fun isClashNode(value: JSONObject) = value.has("type") && value.has("name") && !value.has("tag")
    fun readClashRow(value: String): JSONObject =
        clashProxy(subscriptionYaml(value) as? Map<*, *> ?: error("Invalid proxy mapping"))
    fun capture(target: JSONArray? = null, unnamed: Boolean = false, generate: () -> JSONObject) {
        try {
            val node = generate()
            val tag = node.getString("tag")
            require(tag.isNotBlank() && node.getString("type").isNotBlank())
            val resolved = if (unnamed && tag in usedTags) {
                generateSequence(2) { it + 1 }.map { "$tag ($it)" }.first { it !in usedTags }
            } else tag
            require(usedTags.add(resolved))
            if (resolved != tag) node.put("tag", resolved)
            (target ?: if (node.getString("type") in setOf("wireguard", "tailscale")) endpoints else outs).put(node)
        } catch (_: Exception) { failures++ }
    }
    if (isWireGuard(text)) {
        capture(endpoints) { parseWireGuard(text) }
    } else if (proxyYamlKey.containsMatchIn(text) || document?.has("proxies") == true) {
        val root = subscriptionYaml(text) as? Map<*, *> ?: error("Invalid YAML subscription")
        val nodes = root["proxies"] as? List<*> ?: error("Missing proxy list")
        for (node in nodes) capture { clashProxy(node as? Map<*, *> ?: error("Invalid proxy entry")) }
    } else if (document != null && isClashNode(document)) {
        capture { readClashRow(text) }
    } else if (document?.has("servers") == true && !document.has("outbounds") && !document.has("inbounds")) {
        val servers = document.getJSONArray("servers")
        for (i in 0 until servers.length()) capture(outs,
            unnamed = servers.optJSONObject(i)?.optString("remarks").isNullOrBlank()) {
            val node = servers.getJSONObject(i)
            val host = node.getString("server")
            val port = node.getInt("server_port")
            val tag = node.optString("remarks").ifBlank { "ss · $host:$port" }
            JSONObject().put("type", "shadowsocks").put("tag", tag).address(host, port)
                .put("method", node.getString("method")).put("password", node.getString("password")).also {
                    require(it.getString("password").isNotEmpty())
                    addPlugin(it, node.optString("plugin"), node.optString("plugin_opts").ifEmpty { null })
                }
        }
    } else if (document != null && (document.has("outbounds") || document.has("endpoints") || document.has("type"))) {
        fun take(key: String, dest: JSONArray) {
            if (!document.has(key)) return
            val entries = document.getJSONArray(key)
            for (i in 0 until entries.length()) capture(dest) { entries.getJSONObject(i) }
        }
        take("outbounds", outs)
        take("endpoints", endpoints)
        if (document.has("type") && !document.has("outbounds") && !document.has("endpoints")) {
            capture { document.apply { if (optString("tag").isBlank()) put("tag", "imported-node") } }
        }
    } else if (text.startsWith('[') && !proxySection.containsMatchIn(text) &&
        text.drop(1).trimStart().firstOrNull() in setOf('{', ']', '"', 'n', 't', 'f', '[')) {
        val reader = org.json.JSONTokener(text)
        val nodes = reader.nextValue() as JSONArray
        require(reader.nextClean() == '\u0000') { "Unexpected content after JSON list" }
        // A plain list can mix native outbounds and endpoints. Clash list records are recognized individually.
        val yamlItems by lazy { (subscriptionYaml(text) as? List<*>).orEmpty() }
        for (i in 0 until nodes.length()) capture {
            val node = nodes.getJSONObject(i)
            if (isClashNode(node)) clashProxy(yamlItems.getOrNull(i) as? Map<*, *> ?: error("Invalid Clash list"))
            else node
        }
    } else {
        configRows(text).forEach { line ->
            val share = sharePrefix.containsMatchIn(line)
            val unnamed = share && line.substringAfter('#', "").isBlank() &&
                !Regex("(?:[?&])remarks?=[^&#]+", RegexOption.IGNORE_CASE).containsMatchIn(line)
            capture(unnamed = unnamed) {
            when {
                share -> parseShare(line)
                line.startsWith('{') -> {
                    val node = runCatching { JSONObject(line) }.getOrNull()
                    if (node == null || isClashNode(node)) readClashRow(line)
                    else node
                }
                else -> parsePolicyLine(line)
            }
        } }
    }
    if (outs.length() > 0) native.put("outbounds", outs)
    if (endpoints.length() > 0) native.put("endpoints", endpoints)
    require(native.length() > 0) { "No usable subscription entries" }
    return SubscriptionInput(native, failures)
}

/** Partial imports may add or update valid entries, but cannot delete absent old nodes. */
internal fun mergedSubscription(previous: String?, incoming: SubscriptionInput): String {
    if (previous == null || incoming.problems == 0) return incoming.bundle.toString()
    val old = JSONObject(previous)
    val result = JSONObject()
    for (key in listOf("outbounds", "endpoints")) {
        val nodes = LinkedHashMap<String, JSONObject>()
        for (source in listOf(old, incoming.bundle)) {
            val arr = source.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) arr.getJSONObject(i).let { nodes[it.getString("tag")] = it }
        }
        if (nodes.isNotEmpty()) result.put(key, JSONArray(nodes.values))
    }
    return result.toString()
}

/** Group/detour graphs retain every tag; remove only equivalent entries from flat lists. */
internal fun deduplicateFlatNodes(bundle: JSONObject, pinned: Set<String>): JSONObject {
    val nodes = bundle.optJSONArray("outbounds") ?: return bundle
    if (bundle.optJSONArray("endpoints")?.length()?.let { it > 0 } == true) return bundle
    val entries = (0 until nodes.length()).map(nodes::getJSONObject)
    if (entries.any { it.has("detour") || it.has("outbounds") || it.has("default") }) return bundle
    fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
            JSONObject.quote(key) + ":" + canonical(value.opt(key))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { i -> canonical(value.opt(i)) }
        is String -> JSONObject.quote(value)
        else -> value?.toString() ?: "null"
    }
    val seen = mutableSetOf<String>()
    fun identity(row: JSONObject): String = canonical(JSONObject(row.toString()).apply { remove("tag") })
    entries.filter { it.optString("tag") in pinned }.forEach { seen.add(identity(it)) }
    val result = entries.filter { it.optString("tag") in pinned || seen.add(identity(it)) }
    return JSONObject(bundle.toString()).put("outbounds", JSONArray(result))
}

package info.nbox

import org.json.JSONObject
import java.net.URI

internal val remoteDnsPresets get() = listOf("1.1.1.1" to "Cloudflare", "8.8.8.8" to "Google", "9.9.9.9" to "Quad9")
internal val directDnsPresets get() = listOf("system" to term(R.string.nx_5b50d7c4b595), "223.5.5.5" to term(R.string.nx_1d99cc69a8ba), "119.29.29.29" to term(R.string.nx_53874092e000))
internal const val PRIVATE_FAKE_V4 = "198.18.0.0/15"
internal const val PRIVATE_FAKE_V6 = "fc00::/18"

internal fun dnsServer(value: String, direct: Boolean): JSONObject {
    val address = value.trim()
    val tag = if (direct) "direct-dns" else "remote-dns"
    val target = JSONObject().put("tag", tag)
    if (direct && address == "system") return target.put("type", "local")
    require(address.isNotBlank())
    val explicit = address.contains("://")
    val scheme = if (explicit) address.substringBefore("://").lowercase(java.util.Locale.ROOT) else if (direct) "udp" else "https"
    require(scheme in setOf("udp", "tcp", "https", "tls", "quic", "h3"))
    val implicitUri = if (address.count { it == ':' } > 1 && !address.startsWith("["))
        "[$address]" else address
    val parsed = URI(if (explicit) address else "$scheme://$implicitUri")
    require(parsed.rawUserInfo == null && parsed.rawQuery == null && parsed.rawFragment == null)
    val host = requireNotNull(parsed.host).removePrefix("[").removeSuffix("]")
    val path = parsed.rawPath.orEmpty()
    require(scheme in setOf("https", "h3") || path.isEmpty() || path == "/")
    target.put("type", scheme).put("server", host)
    if (parsed.port != -1) { require(parsed.port in 1..65535); target.put("server_port", parsed.port) }
    if (path.isNotEmpty() && scheme in setOf("https", "h3")) target.put("path", path)
    if (':' !in host && !host.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))) {
        target.put("domain_resolver", if (direct) "system-bootstrap" else "direct-dns")
    }
    return target
}

internal fun checkFakePrefix(value: String, ipv6: Boolean): String {
    val text = value.trim()
    val host = text.substringBefore('/')
    val prefix = text.substringAfter('/', "").toIntOrNull()
    require(host.isNotBlank() && prefix != null && prefix in 1..(if (ipv6) 128 else 32))
    if (ipv6) {
        require(':' in host && '%' !in host && URI("http://[$host]").host != null)
    } else {
        val parts = host.split('.')
        require(parts.size == 4 && parts.all { it.isNotEmpty() && it.all(Char::isDigit) && (it.toIntOrNull() ?: -1) in 0..255 })
    }
    return text
}

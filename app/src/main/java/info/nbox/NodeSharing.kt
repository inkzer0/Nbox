package info.nbox

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun shareDocument(profile: NativeProfile, tag: String): String {
    if (profile.full) return profile.document
    val draft = editableNode(profile, tag)
    val raw = draft.raw
    val endpoint = raw.optString("type") in setOf("wireguard", "tailscale")
    val hasDependencies = raw.optString("detour").isNotBlank() || (raw.optJSONArray("outbounds")?.length() ?: 0) > 0
    if (hasDependencies) return profile.document
    val result = JSONObject().put(if (endpoint) "endpoints" else "outbounds", org.json.JSONArray().put(raw))
    return result.toString()
}

@Composable
internal fun ShareNodeDialog(document: String, close: () -> Unit) {
    val context = LocalContext.current
    var requestedQr by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(requestedQr) {
        if (requestedQr) withContext(Dispatchers.Default) {
            runCatching {
                val matrix = QRCodeWriter().encode(document, BarcodeFormat.QR_CODE, 500, 500,
                    mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 2))
                val colors = IntArray(matrix.width * matrix.height) { pixel ->
                    if (matrix.get(pixel % matrix.width, pixel / matrix.width)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                }
                Bitmap.createBitmap(colors, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
            }
        }.let { it.onSuccess { qr -> image = qr }.onFailure { error = true } }
    }
    AlertDialog(onDismissRequest = close, title = { Text(term(R.string.nx_4eae8fa05ae6)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(term(R.string.nx_b7805e8a0539))
            image?.let { Image(it.asImageBitmap(), contentDescription = term(R.string.nx_a83451ab5b78), modifier = Modifier.size(230.dp)) }
            if (error) Text(term(R.string.nx_608d147788fc))
            if (!requestedQr) OutlinedButton(
                enabled = document.toByteArray(Charsets.UTF_8).size <= 2100,
                onClick = { requestedQr = true }) { Text(term(R.string.nx_e0e6bffae711)) }
        }
    }, confirmButton = {
        TextButton(onClick = {
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, document)
            runCatching { context.startActivity(Intent.createChooser(intent, term(R.string.nx_72164ffbd077))) }
        }) { Text(term(R.string.nx_13a1c63fb5dc)) }
    }, dismissButton = { TextButton(onClick = close) { Text(term(R.string.nx_3fd47edce45b)) } })
}

/** Emit a standard share URI only if it preserves the complete native node on reimport. */
internal fun shareUri(profile: NativeProfile, tag: String): String? = runCatching {
    if (profile.full) return null
    val raw = editableNode(profile, tag).raw
    val type = raw.getString("type")
    val scheme = if (type == "shadowsocks") "ss" else type
    require(scheme in setOf("ss", "socks", "vless", "vmess", "trojan", "hysteria2", "tuic", "anytls"))
    fun part(v: String): String = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
    val server = raw.getString("server").removePrefix("[").removeSuffix("]")
    val host = if (':' in server) "[$server]" else server
    val port = raw.optInt("server_port", 443)
    val parameters = linkedMapOf<String, String>()
    fun transfer(value: JSONObject, from: String, to: String = from) {
        if (value.has(from)) parameters[to] = value.getString(from)
    }
    val user = when (scheme) {
        "ss" -> {
            if (raw.has("plugin")) parameters["plugin"] =
                raw.getString("plugin") + raw.optString("plugin_opts").takeIf(String::isNotEmpty)?.let { ";$it" }.orEmpty()
            java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("${raw.getString("method")}:${raw.getString("password")}".toByteArray(Charsets.UTF_8))
        }
        "socks" -> if (raw.has("username")) part(raw.getString("username")) + ":" + part(raw.optString("password")) else ""
        "vless", "vmess" -> {
            transfer(raw, "packet_encoding", "packetEncoding"); transfer(raw, "flow"); transfer(raw, "security", "encryption")
            part(raw.getString("uuid"))
        }
        "tuic" -> {
            transfer(raw, "congestion_control"); transfer(raw, "udp_relay_mode")
            part(raw.getString("uuid")) + ":" + part(raw.getString("password"))
        }
        else -> part(raw.getString("password"))
    }
    if (scheme == "hysteria2") {
        val obfs = raw.optJSONObject("obfs")
        if (obfs != null) { transfer(obfs, "type", "obfs"); transfer(obfs, "password", "obfs-password") }
        raw.optJSONArray("server_ports")?.let { rows ->
            parameters["mport"] = (0 until rows.length()).joinToString(",") { rows.getString(it) }
        }
    }
    raw.optJSONObject("tls")?.takeIf { it.optBoolean("enabled") }?.let { tls ->
        val reality = tls.optJSONObject("reality")?.takeIf { it.optBoolean("enabled") }
        parameters["security"] = if (reality != null) "reality" else "tls"
        if (reality != null) { transfer(reality, "public_key", "pbk"); transfer(reality, "short_id", "sid") }
        transfer(tls, "server_name", "sni")
        tls.optJSONArray("alpn")?.let { a -> parameters["alpn"] = (0 until a.length()).joinToString(",") { a.getString(it) } }
        for (key in listOf("insecure", "disable_sni")) if (tls.optBoolean(key)) parameters[key] = "1"
        tls.optJSONObject("utls")?.takeIf { it.optBoolean("enabled") }?.let { transfer(it, "fingerprint", "fp") }
    }
    raw.optJSONObject("transport")?.let { t ->
        transfer(t, "type"); transfer(t, "path"); transfer(t, "service_name", "serviceName")
        transfer(t, "max_early_data", "ed"); transfer(t, "early_data_header_name", "eh")
        when (t.getString("type")) {
            "ws" -> t.optJSONObject("headers")?.let { transfer(it, "Host", "host") }
            "http" -> t.optJSONArray("host")?.let { a -> parameters["host"] = (0 until a.length()).joinToString(",") { a.getString(it) } }
            else -> transfer(t, "host")
        }
    }
    val suffix = parameters.entries.joinToString("&") { (key, value) -> part(key) + "=" + part(value) }
    val result = "$scheme://${if (user.isNotEmpty()) "$user@" else ""}$host:$port${if (suffix.isEmpty()) "" else "?$suffix"}#${part(tag)}"
    require(sameShareShape(raw, parseShare(result)))
    result
}.getOrNull()

private fun sameShareShape(a: Any?, b: Any?): Boolean = when {
    a is JSONObject && b is JSONObject -> {
        val axes = (a.keys().asSequence().toSet() + b.keys().asSequence().toSet())
        axes.all { key ->
            if (key == "insecure" && (a.opt(key) == null || a.opt(key) == false) &&
                (b.opt(key) == null || b.opt(key) == false)) true
            else sameShareShape(a.opt(key), b.opt(key))
        }
    }
    a is org.json.JSONArray && b is org.json.JSONArray ->
        a.length() == b.length() && (0 until a.length()).all { sameShareShape(a.opt(it), b.opt(it)) }
    else -> a == b
}

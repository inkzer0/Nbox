package info.nbox

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun NodeEditor(initial: NodeDraft, close: () -> Unit, save: (JSONObject) -> Unit) {
    val original = initial.raw
    var type by remember(initial) { mutableStateOf(original.getString("type")) }
    var rawMode by remember(initial) { mutableStateOf(type !in visualProtocols.map { it.first }) }
    var raw by remember(initial) { mutableStateOf(original.toString(2)) }
    var invalid by remember(initial) { mutableStateOf(false) }
    var basic by remember(initial) { mutableStateOf(emptyMap<String, String>()) }
    var tls by remember(initial) { mutableStateOf(emptyMap<String, String>()) }
    var transport by remember(initial) { mutableStateOf(emptyMap<String, String>()) }
    val originalTls = original.optJSONObject("tls")
    var tlsMode by remember(initial) { mutableStateOf(when {
        originalTls?.optJSONObject("reality")?.optBoolean("enabled") == true -> "reality"
        originalTls?.optBoolean("enabled") == true || type in tlsRequired -> "tls"
        else -> "none"
    }) }
    var insecure by remember(initial) { mutableStateOf(originalTls?.optBoolean("insecure") == true) }
    var transportType by remember(initial) { mutableStateOf(original.optJSONObject("transport")?.optString("type").orEmpty().ifBlank { "tcp" }) }

    fun putValues(target: JSONObject, changed: Map<String, String>, integers: Set<String> = emptySet()) {
        for ((key, value) in changed) {
            if (value.isBlank()) target.remove(key)
            else if (key in integers) target.put(key, value.trim().toInt())
            else target.put(key, value)
        }
    }
    fun formatVisual(): JSONObject {
        val node = if (initial.tag == null) JSONObject() else JSONObject(original.toString())
        node.put("type", type)
        putValues(node, basic, setOf("server_port", "alter_id", "up_mbps", "down_mbps"))
        if (type == "hysteria2") {
            val newObfs = basic["obfs_password"]
            node.remove("obfs_password")
            basic["server_ports"]?.let { value ->
                val ports = value.split(',').map(String::trim).filter(String::isNotEmpty)
                if (ports.isEmpty()) node.remove("server_ports") else node.put("server_ports", JSONArray(ports))
            }
            if (newObfs != null) {
                if (newObfs.isEmpty()) node.remove("obfs") else node.put("obfs",
                    (node.optJSONObject("obfs") ?: JSONObject()).put("type", "salamander").put("password", newObfs))
            }
        }
        require(node.getString("tag").isNotBlank() && node.getString("server").isNotBlank())
        require(node.getInt("server_port") in 1..65535)
        if (type in visualTls) {
            if (tlsMode == "none") {
                if (originalTls != null) node.put("tls", JSONObject(originalTls.toString()).put("enabled", false))
            } else {
                val cfg = if (originalTls == null) JSONObject() else JSONObject(originalTls.toString())
                putValues(cfg, tls.filterKeys { it in setOf("server_name", "certificate") })
                cfg.put("enabled", true).put("insecure", insecure)
                tls["alpn"]?.let { cfg.put("alpn", JSONArray(it.split(',').map(String::trim).filter(String::isNotEmpty))) }
                tls["fingerprint"]?.let {
                    val u = cfg.optJSONObject("utls") ?: JSONObject()
                    if (it.isEmpty()) u.put("enabled", false) else u.put("enabled", true).put("fingerprint", it)
                    cfg.put("utls", u)
                }
                if (tlsMode == "reality") {
                    val reality = cfg.optJSONObject("reality") ?: JSONObject()
                    reality.put("enabled", true)
                    putValues(reality, tls.filterKeys { it == "public_key" || it == "short_id" })
                    require(reality.optString("public_key").isNotBlank())
                    cfg.put("reality", reality)
                } else cfg.optJSONObject("reality")?.put("enabled", false)
                node.put("tls", cfg)
            }
        }
        if (type in visualTransport) {
            if (transportType == "tcp") node.remove("transport")
            else {
                val old = original.optJSONObject("transport")
                val inner = if (old?.optString("type") == transportType) JSONObject(old.toString()) else JSONObject()
                inner.put("type", transportType)
                putValues(inner, transport.filterKeys {
                    it in setOf("path", "service_name", "max_early_data", "early_data_header_name")
                }, setOf("max_early_data"))
                transport["host"]?.let { host ->
                    when (transportType) {
                        "ws" -> inner.put("headers", (inner.optJSONObject("headers") ?: JSONObject()).put("Host", host))
                        "http" -> inner.put("host", JSONArray(host.split(',').map(String::trim).filter(String::isNotEmpty)))
                        "httpupgrade" -> inner.put("host", host)
                    }
                }
                node.put("transport", inner)
            }
        }
        return node
    }

    @Composable fun field(key: String, label: String, source: JSONObject = original,
        values: Map<String, String> = basic, update: (Map<String, String>) -> Unit = { basic = it },
        secret: Boolean = false, initialValue: String? = null) {
        OutlinedTextField(values[key] ?: initialValue ?: source.optString(key, ""), { content ->
            update(values + (key to content)); invalid = false
        }, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
    }

    AlertDialog(onDismissRequest = close, title = { Text(if (initial.tag == null) term(R.string.nx_771b4e0346ae) else term(R.string.nx_eca9fae87092)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (rawMode) {
                Text(term(R.string.nx_7d54a2cfa255))
                OutlinedTextField(raw, { raw = it; invalid = false }, label = { Text(term(R.string.nx_b855dd0b3b6d)) },
                    maxLines = 12, modifier = Modifier.fillMaxWidth())
            } else {
                if (initial.tag == null) {
                    Choice(term(R.string.nx_ab2f31f30acf), type, visualProtocols) {
                        if (it != type) {
                            type = it; basic = emptyMap(); tls = emptyMap(); transport = emptyMap()
                            tlsMode = if (it in tlsRequired) "tls" else "none"; transportType = "tcp"
                        }
                    }
                    field("tag", term(R.string.nx_fab413d7b09e))
                } else Text(term(R.string.nx_4026da3df39a, initial.tag, type))
                field("server", term(R.string.nx_2388cbc6a486))
                field("server_port", term(R.string.nx_e71ac32b544b))
                if (type == "shadowsocks") field("method", term(R.string.nx_c211bd317edf))
                if (type in setOf("vless", "vmess", "tuic")) field("uuid", "UUID")
                if (type in setOf("http", "socks")) field("username", term(R.string.nx_1a3f0617d6de))
                if (type != "vless" && type != "vmess") field("password", term(R.string.nx_a621ab606db2), secret = true)
                if (type == "vless") field("flow", "Flow")
                if (type == "vmess") { field("security", term(R.string.nx_99b7b809d45f)); field("alter_id", "Alter ID") }
                if (type in setOf("vless", "vmess")) field("packet_encoding", term(R.string.nx_a29720da16ec))
                if (type == "hysteria2") {
                    field("obfs_password", term(R.string.nx_96c2ba13bb70), initialValue = original.optJSONObject("obfs")?.optString("password").orEmpty(), secret = true)
                    field("server_ports", term(R.string.hopping_ports), initialValue = original.optJSONArray("server_ports")
                        ?.let { a -> (0 until a.length()).joinToString(",") { a.getString(it) } } ?: original.optString("server_ports"))
                    field("up_mbps", term(R.string.nx_19655b685a22)); field("down_mbps", term(R.string.nx_9da06013b1e4))
                }
                if (type == "tuic") { field("congestion_control", term(R.string.nx_cef4c378465e)); field("udp_relay_mode", term(R.string.nx_4e4235f90eb5)) }
                if (type in visualTls) {
                    val modes = buildList {
                        if (type !in tlsRequired) add("none" to term(R.string.nx_3fd47edce45b))
                        add("tls" to "TLS")
                        if (type in visualTransport) add("reality" to "REALITY")
                    }
                    Choice("TLS", tlsMode, modes) { tlsMode = it }
                    if (tlsMode != "none") {
                        val cfg = originalTls ?: JSONObject()
                        field("server_name", "SNI", cfg, tls, { tls = it })
                        field("alpn", term(R.string.nx_bd1974abb81a), cfg, tls, { tls = it }, initialValue =
                            cfg.optJSONArray("alpn")?.let { a -> (0 until a.length()).joinToString(",") { a.getString(it) } })
                        field("fingerprint", term(R.string.nx_ddda9c0d1384), cfg.optJSONObject("utls") ?: JSONObject(), tls, { tls = it })
                        OptionSwitch(term(R.string.nx_134e37fd77ce), term(R.string.nx_7e1abe42dd6f), insecure) { insecure = it }
                        if (tlsMode == "reality") {
                            val reality = cfg.optJSONObject("reality") ?: JSONObject()
                            field("public_key", term(R.string.nx_740231299c8a), reality, tls, { tls = it })
                            field("short_id", "REALITY Short ID", reality, tls, { tls = it })
                        }
                    }
                }
                if (type in visualTransport) {
                    Choice(term(R.string.nx_a2f59f64d262), transportType, listOf("tcp" to "TCP", "ws" to "WebSocket", "grpc" to "gRPC",
                        "http" to "HTTP", "httpupgrade" to "HTTP Upgrade", "quic" to "QUIC")) {
                        transportType = it; transport = emptyMap()
                    }
                    val inner = original.optJSONObject("transport")
                        ?.takeIf { it.optString("type") == transportType } ?: JSONObject()
                    when (transportType) {
                        "ws", "http", "httpupgrade" -> {
                            field("path", term(R.string.nx_77e1ea5c5688), inner, transport, { transport = it })
                            val rawHost = when (transportType) {
                                "ws" -> inner.optJSONObject("headers")?.optString("Host").orEmpty()
                                "http" -> inner.optJSONArray("host")?.let { a -> (0 until a.length()).joinToString(",") { a.getString(it) } }
                                    ?: inner.optString("host")
                                else -> inner.optString("host")
                            }
                            field("host", "Host", inner, transport, { transport = it }, initialValue = rawHost)
                            if (transportType == "ws") {
                                field("max_early_data", term(R.string.nx_af75b13df104), inner, transport, { transport = it })
                                field("early_data_header_name", "Early Data Header", inner, transport, { transport = it })
                            }
                        }
                        "grpc" -> field("service_name", term(R.string.nx_bc2eb3d41a98), inner, transport, { transport = it })
                    }
                }
                TextButton(onClick = {
                    raw = runCatching { formatVisual().toString(2) }.getOrElse { original.toString(2) }
                    rawMode = true
                }) { Text(term(R.string.nx_98a4dca38de4)) }
            }
            if (invalid) Text(term(R.string.nx_cd5598210f25), color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        TextButton(onClick = {
            runCatching { if (rawMode) JSONObject(raw) else formatVisual() }.onSuccess(save).onFailure { invalid = true }
        }) { Text(term(R.string.nx_a3030bf8f16d)) }
    }, dismissButton = { TextButton(onClick = close) { Text(term(R.string.nx_2cd0f3be8738)) } })
}

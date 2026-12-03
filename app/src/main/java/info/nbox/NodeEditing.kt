package info.nbox

import org.json.JSONArray
import org.json.JSONObject

internal data class NodeDraft(val profile: NativeProfile?, val tag: String?, val raw: JSONObject)

internal fun editableNode(profile: NativeProfile, tag: String): NodeDraft {
    require(!profile.full)
    val json = JSONObject(profile.document)
    for (key in listOf("outbounds", "endpoints")) {
        val rows = json.optJSONArray(key) ?: continue
        for (i in 0 until rows.length()) {
            val node = rows.getJSONObject(i)
            if (node.getString("tag") == tag) return NodeDraft(profile, tag, node)
        }
    }
    error("Node unavailable")
}
internal fun newDraft(group: NativeProfile? = null) = NodeDraft(group, null, JSONObject().put("type", "shadowsocks"))

internal fun replaceNode(draft: NodeDraft, raw: JSONObject): NativeProfile {
    val target = JSONObject(raw.toString())
    val tag = target.getString("tag")
    require(tag.isNotBlank() && target.getString("type").isNotBlank())
    if (draft.profile == null) return parseNativeProfile(target.toString())
    val profile = draft.profile
    if (draft.tag == null) return appendGroup(profile, parseNativeProfile(target.toString()))
    require(draft.tag == tag) { "A node tag must not change its native references" }
    val config = JSONObject(profile.document)
    for (name in listOf("outbounds", "endpoints")) {
        val items = config.optJSONArray(name) ?: continue
        for (i in 0 until items.length()) {
            if (items.getJSONObject(i).getString("tag") == tag) {
                items.put(i, target)
                return profile.copy(document = config.toString())
            }
        }
    }
    error("Node unavailable")
}

internal fun appendGroup(group: NativeProfile, incoming: NativeProfile): NativeProfile {
    require(!group.full && !incoming.full)
    val existing = JSONObject(group.document)
    val addition = JSONObject(incoming.document)
    val tags = hashSetOf<String>()
    for (key in listOf("outbounds", "endpoints")) {
        for (bundle in listOf(existing, addition)) {
            val items = bundle.optJSONArray(key) ?: continue
            for (i in 0 until items.length()) require(tags.add(items.getJSONObject(i).getString("tag"))) {
                "A node tag already exists in this group"
            }
        }
    }
    for (key in listOf("outbounds", "endpoints")) {
        val items = addition.optJSONArray(key) ?: continue
        val target = existing.optJSONArray(key) ?: JSONArray().also { existing.put(key, it) }
        for (i in 0 until items.length()) target.put(items.getJSONObject(i))
    }
    val document = existing.toString()
    require(document.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES)
    return group.copy(document = document)
}

internal val visualProtocols = listOf(
    "shadowsocks" to "Shadowsocks", "vmess" to "VMess", "vless" to "VLESS", "trojan" to "Trojan",
    "hysteria2" to "Hysteria2", "tuic" to "TUIC", "anytls" to "AnyTLS",
    "http" to "HTTP", "socks" to "SOCKS",
)
internal val visualTls = setOf("vmess", "vless", "trojan", "hysteria2", "tuic", "anytls", "http")
internal val visualTransport = setOf("vmess", "vless", "trojan")
internal val tlsRequired = setOf("trojan", "hysteria2", "tuic", "anytls")

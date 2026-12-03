package info.nbox

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class SubscriptionInputTest {
    @Test fun base64TextAndPartialRefreshPreserveOldNodes() {
        val old = parseSubscriptionInput("ss://aes-128-gcm:secret@old.example:1443#old").bundle.toString()
        val text = "ss://aes-128-gcm:a%2Bb%3Ac@[2001:db8::1]:443#new\nunsupported://broken"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
        val parsed = parseSubscriptionInput(encoded)
        val merged = JSONObject(mergedSubscription(old, parsed)).getJSONArray("outbounds")
        assertEquals(1, parsed.problems)
        assertEquals(listOf("old", "new"), (0 until merged.length()).map { merged.getJSONObject(it).getString("tag") })
        assertEquals("a+b:c", merged.getJSONObject(1).getString("password"))
        assertEquals("2001:db8::1", merged.getJSONObject(1).getString("server"))
    }

    @Test fun realityKeepsLeadingZerosAndWebsocketOptions() {
        val parsed = parseSubscriptionInput(
            "vless://c9c33cb0-2f4b-467c-a9a6-6199d0bb839a@node.example:443?security=reality&pbk=public&sid=000041&type=ws&path=%2Fweb&ed=4&eh=X-Early#node"
        ).bundle.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("000041", parsed.getJSONObject("tls").getJSONObject("reality").getString("short_id"))
        val transport = parsed.getJSONObject("transport")
        assertEquals("/web", transport.getString("path"))
        assertEquals(4, transport.getInt("max_early_data"))
        assertEquals("X-Early", transport.getString("early_data_header_name"))
    }

    @Test fun yamlOnlyImportsProxiesNeverRules() {
        val doc = """
            proxies:
              - {name: safe, type: ss, server: node.example, port: 443, cipher: aes-128-gcm, password: '123'}
              - {name: omitted, type: unsupported, server: node.example, port: 443}
            rules:
              - MATCH,DIRECT
        """.trimIndent()
        val parsed = parseSubscriptionInput(doc)
        assertEquals(1, parsed.problems)
        assertFalse(parsed.bundle.has("rules"))
        assertEquals("123", parsed.bundle.getJSONArray("outbounds").getJSONObject(0).getString("password"))
    }

    @Test fun wireguardIniKeepsPeersWithoutApplyingScriptOrDns() {
        val doc = """
            [Interface]
            PrivateKey = keyToken=
            Address = 10.10.10.1/32, fd01::1/128
            DNS = 1.2.3.4
            PostUp = ignored
            [Peer]
            PublicKey = publicToken=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = [2001:db8::2]:51820
            PersistentKeepalive = 20
        """.trimIndent()
        val node = parseSubscriptionInput(doc).bundle.getJSONArray("endpoints").getJSONObject(0)
        assertEquals("keyToken=", node.getString("private_key"))
        assertEquals(2, node.getJSONArray("address").length())
        assertEquals("2001:db8::2", node.getJSONArray("peers").getJSONObject(0).getString("address"))
        assertFalse(node.has("dns"))
        assertFalse(node.has("PostUp"))
    }
}

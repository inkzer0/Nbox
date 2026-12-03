package info.nbox

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Base64

class SubStoreCompatibilityTest {
    private val uuid = "c9c33cb0-2f4b-467c-a9a6-6199d0bb839a"
    private fun base64(raw: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())
    private val privateKey = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() })
    private val publicKey = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 81).toByte() })
    private val legacyVmess get() = "vmess://${base64("auto:$uuid@[2001:db8::2]:443")}?remarks=Legacy%20VMess&tls=1&obfs=websocket&obfsParam=ws.example.com&peer=tls.example.com&path=%2Ftest&ed=2048"
    private val legacyVless get() = "vless://${base64("none:$uuid@node.example:443")}?remarks=Legacy%20VLESS&tls=1&xtls=2&peer=tls.example.com&fingerprint=chrome"
    private val wg get() = "wg://$privateKey@[2001:db8::1]?publickey=$publicKey&address=10.8.0.2%2F24%2Cfd01%3A%3A2&reserved=1%2C2%2C3&mtu=1420#wg-test"
    private val hopping = "hy2://s%2Bcret@[2001:db8::10]:444-446,8443?hop-interval=30&obfs=salamander&obfs-password=mask&upmbps=30#hy2-test"
    private val hysteria = "hysteria://node.example:443?auth=secret&upmbps=15&downmbps=25&obfs=xplus&obfsParam=mask&alpn=hysteria#hy1-test"

    @Test fun legacyShadowrocketVmessKeepsTransportAndIdentity() {
        val node = parseShare(legacyVmess)
        assertEquals("Legacy VMess", node.getString("tag"))
        assertEquals(uuid, node.getString("uuid"))
        assertEquals("2001:db8::2", node.getString("server"))
        assertEquals("tls.example.com", node.getJSONObject("tls").getString("server_name"))
        val transport = node.getJSONObject("transport")
        assertEquals("ws", transport.getString("type"))
        assertEquals("/test", transport.getString("path"))
        assertEquals(2048, transport.getInt("max_early_data"))
        assertEquals("ws.example.com", transport.getJSONObject("headers").getString("Host"))
    }

    @Test fun vmessJsonFragmentAndLegacyVlessKeepTlsSettings() {
        val data = base64("""{"ps":"fallback","add":"node.example","port":443,"id":"$uuid","net":"tcp","tls":true,"peer":"json.example"}""")
        val json = parseShare("vmess://$data#Named%20VMess")
        assertEquals("Named VMess", json.getString("tag"))
        assertEquals("json.example", json.getJSONObject("tls").getString("server_name"))
        val vless = parseShare(legacyVless)
        assertEquals("xtls-rprx-vision", vless.getString("flow"))
        assertEquals("chrome", vless.getJSONObject("tls").getJSONObject("utls").getString("fingerprint"))
        val plain = parseShare("vless://$uuid@node.example:443?obfs=websocket&obfsParam=ws.example&tls=1")
        assertEquals("ws.example", plain.getJSONObject("transport").getJSONObject("headers").getString("Host"))
    }

    @Test fun mixedWireGuardLinksBecomeEndpointsAndPreserveIpv6() {
        val mixed = parseSubscriptionInput("$legacyVmess\n$wg\nwg://bad")
        assertEquals(1, mixed.problems)
        assertEquals(1, mixed.bundle.getJSONArray("outbounds").length())
        val endpoint = mixed.bundle.getJSONArray("endpoints").getJSONObject(0)
        assertEquals(privateKey, endpoint.getString("private_key"))
        assertEquals("fd01::2/128", endpoint.getJSONArray("address").getString(1))
        val peer = endpoint.getJSONArray("peers").getJSONObject(0)
        assertEquals("2001:db8::1", peer.getString("address"))
        assertEquals(51820, peer.getInt("port"))
        assertEquals(publicKey, peer.getString("public_key"))
        assertEquals("""["0.0.0.0/0","::/0"]""", peer.getJSONArray("allowed_ips").toString())
        assertEquals("[1,2,3]", peer.getJSONArray("reserved").toString())
        assertEquals(1, parseSubscriptionInput("[$endpoint]").bundle.getJSONArray("endpoints").length())
    }

    @Test fun mihomoWireGuardPeerFieldsAndAnchoredYamlArePreserved() {
        val yaml = """
            shared: &peer {public-key: $publicKey, server: node.example, port: 51821}
            "proxies":
              - name: wg-yaml
                type: wireguard
                ip: 10.8.0.2
                ip-cidr: 24
                private-key: $privateKey
                peers:
                  - <<: *peer
                    allowed-ips: [10.0.0.0/8]
                    persistent-keepalive-interval: 25
            dns: {enable: true}
            rules: [MATCH,DIRECT]
        """.trimIndent()
        val parsed = parseSubscriptionInput(yaml)
        assertEquals(0, parsed.problems)
        assertFalse(parsed.bundle.has("dns"))
        val peer = parsed.bundle.getJSONArray("endpoints").getJSONObject(0).getJSONArray("peers").getJSONObject(0)
        assertEquals(51821, peer.getInt("port"))
        assertEquals(25, peer.getInt("persistent_keepalive_interval"))
        assertEquals("""["10.0.0.0/8"]""", peer.getJSONArray("allowed_ips").toString())
    }

    @Test fun mixedRowsKeepScalarSpellingAndSkipNonProxySections() {
        val inline = "{ name: yaml-node, type: ss, server: yaml.example, port: 443, cipher: aes-128-gcm, password: 000041 }"
        val input = """
            [General]
            dns-server = 192.0.2.1
            [Proxy]
            $inline
            $legacyVmess
            named = ss, surge.example, 443, encrypt-method=aes-128-gcm, password=secret
            [Script]
            ignored = ss, script.example, 443, method=aes-128-gcm, password=excluded
        """.trimIndent()
        val parsed = parseSubscriptionInput(base64(input))
        assertEquals(0, parsed.problems)
        val nodes = parsed.bundle.getJSONArray("outbounds")
        assertEquals(3, nodes.length())
        assertEquals("000041", nodes.getJSONObject(0).getString("password"))
        assertEquals("Legacy VMess", nodes.getJSONObject(1).getString("tag"))
        assertEquals("named", nodes.getJSONObject(2).getString("tag"))
        assertEquals(2, parseSubscriptionInput("$inline\n$legacyVmess").bundle.getJSONArray("outbounds").length())
    }

    @Test fun hysteriaNativeOptionsMatchAcrossUriAndYaml() {
        val direct = parseShare(hopping)
        assertEquals("s+cret", direct.getString("password"))
        assertEquals("2001:db8::10", direct.getString("server"))
        assertEquals("""["444:446","8443:8443"]""", direct.getJSONArray("server_ports").toString())
        assertEquals("30s", direct.getString("hop_interval"))
        assertEquals(30, direct.getInt("up_mbps"))
        val yaml = """proxies: [{name: hy, type: hysteria2, server: node.example, port: 443, ports: '444-446,8443', hop-interval: 30, password: foo}]"""
        val node = parseSubscriptionInput(yaml).bundle.getJSONArray("outbounds").getJSONObject(0)
        assertEquals(direct.getJSONArray("server_ports").toString(), node.getJSONArray("server_ports").toString())
        assertEquals("30s", node.getString("hop_interval"))
        assertEquals("mask", parseShare(hysteria).getString("obfs"))
    }

    @Test fun htmlAndIncompatibleSecurityAreNotImported() {
        assertThrows(IllegalArgumentException::class.java) { parseSubscriptionInput(base64("<!DOCTYPE html>\n$legacyVmess")) }
        assertThrows(IllegalArgumentException::class.java) { parseShare("$hopping&pinSHA256=fake".replace("#hy2-test", "")) }
        assertThrows(IllegalArgumentException::class.java) {
            parseSubscriptionInput("proxies: [{name: socks, type: socks5, server: node.example, port: 443, tls: true}]")
        }
    }

    @Test fun loonWireGuardKeepsPeerAndSkipsDns() {
        val line = """Loon WG=wireguard,interface-ip=10.0.0.2,interface-ipv6=fd00::2,private-key=$privateKey,mtu=1280,keepalive=25,dns=1.1.1.1,peers=[{endpoint=[2001:db8::9]:51820,public-key=$publicKey,allowed-ips="0.0.0.0/0, ::/0",reserved=[1,2,3]}]"""
        val node = parseSubscriptionInput(line).bundle.getJSONArray("endpoints").getJSONObject(0)
        assertFalse(node.has("dns"))
        val peer = node.getJSONArray("peers").getJSONObject(0)
        assertEquals("2001:db8::9", peer.getString("address"))
        assertEquals(25, peer.getInt("persistent_keepalive_interval"))
        assertEquals("[1,2,3]", peer.getJSONArray("reserved").toString())
    }

    @Test fun rejectsTrailingInputAfterJsonArrayRatherThanReplacingWithPartialList() {
        val node = parseShare(legacyVmess)
        assertThrows(IllegalArgumentException::class.java) { parseSubscriptionInput("[$node]\n$wg") }
    }

    @Test fun malformedJsonRowIsSkippedWithoutDroppingHealthyRows() {
        val input = """
            {"type":"socks","tag":"broken","server":"example.test","server_port":1080} {}
            ss://aes-128-gcm:fixture@node.example:443#healthy
        """.trimIndent()
        val result = parseSubscriptionInput(input)
        assertEquals(1, result.problems)
        assertEquals(listOf("healthy"), parseNativeProfile(result.bundle.toString()).tags())
    }

    @Test fun generatedSubscriptionsPassPinnedOfficialCore() {
        val core = System.getenv("NBOX_TEST_CORE") ?: return
        val bundle = parseSubscriptionInput(listOf(legacyVmess, legacyVless, wg, hopping, hysteria).joinToString("\n"))
        assertEquals(0, bundle.problems)
        val temp = kotlin.io.path.createTempDirectory("nbox-subscription-check").toFile()
        try {
            val profile = parseNativeProfile(bundle.bundle.toString())
            val config = configForProfile(profile, profile.tags().first(), listOf(profile)) {
                generateBuiltInConfig(Settings(mode = "proxy")) { error("Unexpected preset") }
            }
            assertTrue(JSONObject(config).has("endpoints"))
            val path = File(temp, "config.json").apply { writeText(config) }
            val process = ProcessBuilder(core, "check", "-D", temp.path, "-c", path.path)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.waitFor())
        } finally { temp.deleteRecursively() }
    }
}

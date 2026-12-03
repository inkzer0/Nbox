package info.nbox

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RunConfigTest {
    @Test fun defaultVpnConfigDoesNotSilentlyEnableRoutingPresets() {
        val text = generateBuiltInConfig(Settings()) { error("No bundled rule is enabled by default") }
        val cfg = JSONObject(text)
        val inbound = cfg.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("vpn", configMode(text))
        assertEquals("tun", inbound.getString("type"))
        assertEquals(2, inbound.getJSONArray("address").length())
        assertEquals(2, cfg.getJSONObject("route").getJSONArray("rules").length())
        assertEquals(0, cfg.getJSONObject("route").getJSONArray("rule_set").length())
        assertFalse(cfg.getJSONObject("dns").getBoolean("disable_cache"))
    }

    @Test fun fallbackLocalProxyIsLoopbackOnly() {
        val cfg = generateBuiltInConfig(Settings(mode = "proxy", fakeIp = true)) { error("Unused") }
        assertEquals("proxy", configMode(cfg))
        val json = JSONObject(cfg)
        val listener = json.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("mixed", listener.getString("type"))
        assertEquals("127.0.0.1", listener.getString("listen"))
        assertEquals(0, json.getJSONObject("dns").getJSONArray("rules").length())
    }

    @Test fun remoteDnsUsesNoDetourWhenTheFinalOutboundIsDirect() {
        val fallback = JSONObject(generateBuiltInConfig(Settings(mode = "proxy")) { error("Unused") })
        applyRemoteDnsDetour(fallback, "direct")
        assertFalse(fallback.getJSONObject("dns").getJSONArray("servers").getJSONObject(1).has("detour"))

        val profile = parseNativeProfile("""{"type":"socks","tag":"nbox-direct","server":"127.0.0.1","server_port":1080}""")
        val config = JSONObject(configForProfile(profile, "nbox-direct") {
            generateBuiltInConfig(Settings(mode = "proxy", defaultRoute = "direct")) { error("Unused") }
        })
        assertEquals("nbox-direct_", config.getJSONObject("route").getString("final"))
        assertFalse(config.getJSONObject("dns").getJSONArray("servers").getJSONObject(1).has("detour"))
    }

    @Test fun configHasNonblockingSeedAndOrderedPresets() {
        val cfg = JSONObject(generateBuiltInConfig(Settings(blockQuic = true, blockAds = true, fakeIp = true)) { "/assets/$it.srs" })
        val route = cfg.getJSONObject("route")
        val rules = route.getJSONArray("rules")
        assertEquals("sniff", rules.getJSONObject(0).getString("action"))
        assertEquals("hijack-dns", rules.getJSONObject(1).getString("action"))
        assertEquals("udp", rules.getJSONObject(2).getString("network"))
        assertEquals("geosite-category-ads-all", rules.getJSONObject(3).getJSONArray("rule_set").getString(0))
        val ads = route.getJSONArray("rule_set").getJSONObject(0)
        assertEquals("remote", ads.getString("type"))
        assertEquals("/assets/geosite-category-ads-all.srs", ads.getString("initial_path"))
        assertTrue(cfg.getJSONObject("experimental").getJSONObject("cache_file").getBoolean("enabled"))
    }

    @Test fun optionalValidationWithPinnedOfficialCore() {
        val cli = System.getenv("NBOX_TEST_CORE") ?: return
        val temp = kotlin.io.path.createTempDirectory("nbox-config-check").toFile()
        try {
            val cases = listOf(Settings(), Settings(mode = "proxy"),
                Settings(blockAds = true, blockQuic = true, fakeIp = true),
                Settings(directDns = "223.5.5.5", dnsStrategy = "prefer_ipv6", cache = false))
            for ((index, settings) in cases.withIndex()) {
                val cfg = File(temp, "case$index.json")
                cfg.writeText(generateBuiltInConfig(settings) {
                    File("src/main/assets/rulesets/$it.srs").absolutePath
                })
                val child = ProcessBuilder(cli, "check", "-D", temp.path, "-c", cfg.path)
                    .redirectErrorStream(true).start()
                val output = child.inputStream.bufferedReader().readText()
                assertEquals(output, 0, child.waitFor())
            }
        } finally { temp.deleteRecursively() }
    }
}

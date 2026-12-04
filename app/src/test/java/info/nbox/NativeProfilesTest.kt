package info.nbox

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeProfilesTest {
    @Test fun keepsMixedOutboundsAndEndpointsAndTheirNativeFields() {
        val profile = parseNativeProfile("""
            {
                "outbounds":[{"type":"vless","tag":"primary","server":"example.test","server_port":443,
                    "uuid":"c9c33cb0-2f4b-467c-a9a6-6199d0bb839a",
                    "tls":{"enabled":true,"reality":{"enabled":true,"short_id":"000001"}},
                    "detour":"wg"}],
                "endpoints":[{"type":"wireguard","tag":"wg","peers":[]}]
            }
        """.trimIndent())
        assertEquals(listOf("primary", "wg"), profile.tags())
        val merged = JSONObject(configForProfile(profile, "primary") {
            generateBuiltInConfig(Settings()) { error("unused") }
        })
        val outbound = merged.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("wg", outbound.getString("detour"))
        assertEquals("000001", outbound.getJSONObject("tls").getJSONObject("reality").getString("short_id"))
        assertEquals("wireguard", merged.getJSONArray("endpoints").getJSONObject(0).getString("type"))
        assertEquals(selectorTag(profile), merged.getJSONObject("route").getString("final"))
        assertEquals(selectorTag(profile), merged.getJSONObject("dns").getJSONArray("servers").getJSONObject(1).getString("detour"))
    }

    @Test fun completeConfigIsNotCombinedWithAppSettings() {
        val text = """{"inbounds":[{"type":"mixed"}],"route":{"final":"literal"}}"""
        val profile = parseNativeProfile(text)
        assertTrue(profile.full)
        assertEquals(text, configForProfile(profile,"") { error("Complete native configs are immutable") })
    }

    @Test fun nativeImportRejectsTrailingDocuments() {
        val full = """{"inbounds":[{"type":"mixed"}]}"""
        val nodes = """[{"type":"socks","tag":"a"}]"""
        assertThrows(IllegalArgumentException::class.java) { parseNativeProfile("$full\n{}") }
        assertThrows(IllegalArgumentException::class.java) { parseNativeProfile("$nodes\n[]") }
        assertThrows(IllegalArgumentException::class.java) { parseNativeProfile("$full\u0000{}") }
    }

    @Test fun duplicateTagsRejectNativeBundleRatherThanRetargetingReferences() {
        val text = """{"outbounds":[{"type":"socks","tag":"dupe"}],"endpoints":[{"type":"wireguard","tag":"dupe"}]}"""
        assertThrows(IllegalArgumentException::class.java) { parseNativeProfile(text) }
    }

    @Test fun generatedHelperNeverRenamesAnImportedTag() {
        val profile = parseNativeProfile("""{"type":"socks","tag":"nbox-direct","server":"127.0.0.1","server_port":1234}""")
        val merged = configForProfile(profile, "nbox-direct") { generateBuiltInConfig(Settings()) { error("unused") } }
        val parsed = JSONObject(merged)
        assertEquals("nbox-direct", parsed.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
        assertEquals("nbox-direct_", parsed.getJSONArray("outbounds").getJSONObject(1).getString("tag"))
        assertEquals(selectorTag(profile), parsed.getJSONObject("route").getString("final"))
        val cli = System.getenv("NBOX_TEST_CORE") ?: return
        val dir = kotlin.io.path.createTempDirectory("native-profile").toFile()
        try {
            val path = java.io.File(dir, "config.json").apply { writeText(merged) }
            val child = ProcessBuilder(cli, "check", "-D", dir.path, "-c", path.path).redirectErrorStream(true).start()
            val output = child.inputStream.bufferedReader().readText()
            assertEquals(output, 0, child.waitFor())
        } finally { dir.deleteRecursively() }
    }

    @Test fun runtimeSelectorsUseNewTagsAndKeepTheConfiguredNodeAsDefault() {
        val profile = parseNativeProfile("""[
            {"type":"socks","tag":"first","server":"127.0.0.1","server_port":1080},
            {"type":"socks","tag":"second","server":"127.0.0.1","server_port":1081}
        ]""")
        fun config(tag: String, session: String) = buildProfileConfig(profile, tag, listOf(profile), session) {
            generateBuiltInConfig(Settings()) { error("unused") }
        }
        val first = config("first", "session-a")
        val next = config("second", "session-b")
        val current = JSONObject(next.json)
        val outbounds = current.getJSONArray("outbounds")
        val selector = (0 until outbounds.length()).map(outbounds::getJSONObject).single { it.getString("type") == "selector" }
        assertNotEquals(first.selector, next.selector)
        assertEquals(next.selector, selector.getString("tag"))
        assertEquals("second", selector.getString("default"))
        assertEquals(next.selector, current.getJSONObject("route").getString("final"))
        assertEquals(next.selector, current.getJSONObject("dns").getJSONArray("servers").getJSONObject(1).getString("detour"))
    }
}

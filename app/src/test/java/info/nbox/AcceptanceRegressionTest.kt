package info.nbox

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AcceptanceRegressionTest {
    private fun ss(tag: String, pass: String = "local-test-only") =
        JSONObject().put("tag", tag).put("type", "shadowsocks").put("server", "192.0.2.20")
            .put("server_port", 8388).put("method", "aes-128-gcm").put("password", pass)
    private fun profile(node: JSONObject): NativeProfile = parseNativeProfile(node.toString())
    private fun base() = generateBuiltInConfig(Settings(mode = "proxy")) { error("No rule set expected") }

    @Test fun reusedYamlRegressionRejectsInvalidStructuresAndUnsafeTags() {
        val input = parseSubscriptionInput("proxies:\n  - name: !!str 123\n    type: socks5\n    server: example.com\n    port: 1080\n")
        assertEquals("123", input.bundle.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
        for (bad in listOf("[]", "proxies: {}", "proxies: [not-a-node]", "proxies:\n  - !unsupported {name: fixture}\n")) {
            assertThrows(Exception::class.java) { parseSubscriptionInput(bad) }
        }
    }

    @Test fun isolatesAValidatedBadNodeWithoutDiscardingHealthyNeighbors() {
        val input = parseSubscriptionInput("[${ss("first")},${ss("old")},${ss("last")}]")
        val validated = isolateUnsupportedNodes(input) { document ->
            require("old" !in parseNativeProfile(document.toString()).tags())
        }
        assertEquals(1, validated.problems)
        assertEquals(listOf("first", "last"), parseNativeProfile(validated.bundle.toString()).tags())
    }

    @Test fun refreshKeepsUserOrderAndStopsWhenAReferencedTagDisappears() {
        val previous = parseNativeProfile("[${ss("second")},${ss("first")}]")
        val replacement = parseNativeProfile("[${ss("first")},${ss("second")},${ss("new")}]")
        val ordered = keepSubscriptionOrderAndReferences(replacement.document, previous, setOf("second"))
        assertEquals(listOf("second", "first", "new"), parseNativeProfile(ordered).tags())
        assertThrows(IllegalArgumentException::class.java) {
            keepSubscriptionOrderAndReferences(profile(ss("first")).document, previous, setOf("second"))
        }
    }

    @Test fun routeResolvesExternalNodeByGroupIdentityWithoutEnablingSelector() {
        val selected = profile(ss("shared")).copy(useSelector = false)
        val other = profile(ss("shared", "separate-credential"))
        val reference = HopRef(other.id, "shared").token()
        val config = JSONObject(configForProfile(selected, "shared", listOf(other)) {
            generateBuiltInConfig(Settings(mode = "proxy", defaultRoute = "node", defaultNode = reference)) { error("No seeds") }
        })
        val outbounds = config.getJSONArray("outbounds")
        val rows = (0 until outbounds.length()).map(outbounds::getJSONObject)
        assertFalse(rows.any { it.optString("type") == "selector" })
        val route = config.getJSONObject("route")
        assertEquals("separate-credential", rows.first { it.optString("tag") == route.getString("final") }.getString("password"))
    }

    @Test fun standaloneChainReferencesLandingThroughFront() {
        val front = profile(ss("first"))
        val landing = profile(ss("last"))
        val placeholder = NativeProfile(name = "chain", full = false,
            document = """{"outbounds":[{"type":"selector","tag":"chain","outbounds":[]}]}""",
            frontHop = HopRef(front.id, "first").token(), chainLanding = HopRef(landing.id, "last").token())
        val config = JSONObject(configForProfile(placeholder, "chain", listOf(front, landing), generated = ::base))
        val array = config.getJSONArray("outbounds")
        val byTag = (0 until array.length()).map(array::getJSONObject).associateBy { it.getString("tag") }
        val active = byTag.getValue("chain").getJSONArray("outbounds").getString(0)
        val detour = byTag.getValue(active).getString("detour")
        assertEquals("shadowsocks", byTag.getValue(detour).getString("type"))
    }

    @Test fun officialCoreAcceptsCrossGroupRulesAndNamedChain() {
        val core = System.getenv("NBOX_TEST_CORE") ?: return
        val temp = kotlin.io.path.createTempDirectory("nbox-native-config").toFile()
        try {
            val front = profile(ss("front"))
            val landing = profile(ss("landing"))
            val chain = NativeProfile(name = "chain", full = false,
                document = """{"outbounds":[{"type":"selector","tag":"chain","outbounds":[]}]}""",
                frontHop = HopRef(front.id, "front").token(), chainLanding = HopRef(landing.id, "landing").token())
            val nodes = listOf(front, landing, chain)
            val ref = HopRef(chain.id, "chain").token()
            val rule = RouteRule(name = "site", match = "domain_suffix", expression = "example.com", action = "node", outbound = ref)
                .withConditions(listOf(MatchCondition("domain_suffix", "example.com"), MatchCondition("source_port_range", "15000-65000")))
            val config = configForProfile(landing, "landing", nodes) {
                generateBuiltInConfig(Settings(mode = "proxy", clashApi = true, clashSecret = "local-only-1234567890",
                    clashPort = 19909, logLevel = "debug"), RoutingState(rules = listOf(rule))) { error("No preset") }
            }
            val file = java.io.File(temp, "config.json").also { it.writeText(config) }
            val p = ProcessBuilder(core, "check", "-D", temp.path, "-c", file.path).redirectErrorStream(true).start()
            val report = p.inputStream.bufferedReader().use { it.readText() }
            assertEquals(report, 0, p.waitFor())
        } finally { temp.deleteRecursively() }
    }

    @Test fun sharesOnlyRoundTrippableNativeLinks() {
        val normal = profile(ss("中文 + !", "secret+with&reserved:characters"))
        val link = requireNotNull(shareUri(normal, normal.tags().single()))
        assertEquals(normal.tags().single(), parseShare(link).getString("tag"))
        assertEquals("secret+with&reserved:characters", parseShare(link).getString("password"))
        val advanced = profile(ss("advanced").put("connect_timeout", "2s"))
        assertNull(shareUri(advanced, "advanced"))
        assertEquals("2s", JSONObject(shareDocument(advanced, "advanced")).getJSONArray("outbounds").getJSONObject(0)
            .getString("connect_timeout"))
    }

    @Test fun customLatencyRejectsCredentialsAndNonHttpSchemes() {
        assertEquals("https://example.com/health", checkedProbeUrl(" https://example.com/health "))
        assertEquals("", checkedProbeUrl(" "))
        for (bad in listOf("file:///etc/hosts", "https://user:secret@example.com/a", "https://example.com/a#x"))
            assertThrows(IllegalArgumentException::class.java) { checkedProbeUrl(bad) }
    }
}

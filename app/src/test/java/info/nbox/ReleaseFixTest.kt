package info.nbox

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReleaseFixTest {
    private fun profile(tag: String, host: String = "$tag.example") = parseNativeProfile(
        parseSubscriptionInput("ss://aes-128-gcm:fixture@$host:443#$tag").bundle.toString()
    )

    @Test fun crossGroupPinnedRouteUsesRequestedNodesGroupPolicies() {
        val active = profile("active")
        val front = profile("front")
        val landing = profile("landing")
        val group = profile("pinned").copy(frontHop = HopRef(front.id, "front").token(),
            landingHop = HopRef(landing.id, "landing").token())
        val pinned = RouteRule(name = "pinned", match = "domain_suffix", expression = "service.test", action = "node",
            outbound = HopRef(group.id, "pinned").token())
        val config = configForProfile(active, "active", listOf(active, group, front, landing)) {
            generateBuiltInConfig(Settings(mode = "proxy"), RoutingState(listOf(pinned))) { error("unused") }
        }
        val json = JSONObject(config)
        val route = json.getJSONObject("route").getJSONArray("rules").let { it.getJSONObject(it.length() - 1) }
        val all = json.getJSONArray("outbounds").let { list -> (0 until list.length()).map(list::getJSONObject) }
            .associateBy { it.getString("tag") }
        val first = all.getValue(route.getString("outbound"))
        val next = all.getValue(first.getString("detour"))
        val end = all.getValue(next.getString("detour"))
        assertEquals(listOf("landing.example", "pinned.example", "front.example"), listOf(first, next, end).map { it.getString("server") })
        checkCore(config)
    }

    @Test fun sameGroupPinPreservesItsLandingWithoutRedirectingToCurrentSelection() {
        val base = parseNativeProfile(parseSubscriptionInput(
            "ss://aes-128-gcm:fixture@a.example:443#a\nss://aes-128-gcm:fixture@b.example:443#b"
        ).bundle.toString())
        val exit = profile("exit")
        val active = base.copy(landingHop = HopRef(exit.id, "exit").token())
        val rule = RouteRule(name = "same-group", match = "domain_suffix", expression = "test.example",
            action = "node", outbound = HopRef(active.id, "b").token())
        val config = configForProfile(active, "a", listOf(active, exit)) {
            generateBuiltInConfig(Settings(mode = "proxy"), RoutingState(listOf(rule))) { error("unused") }
        }
        val obj = JSONObject(config)
        val target = obj.getJSONObject("route").getJSONArray("rules").let { it.getJSONObject(it.length() - 1).getString("outbound") }
        val node = obj.getJSONArray("outbounds").let { l -> (0 until l.length()).map(l::getJSONObject) }
            .single { it.getString("tag") == target }
        assertEquals("exit.example", node.getString("server"))
        assertEquals("b", node.getString("detour"))
        checkCore(config)
    }

    @Test fun sameServerUnnamedCredentialsRemainTwoNodes() {
        val result = parseSubscriptionInput("ss://aes-128-gcm:first@node.example:443\nss://aes-128-gcm:second@node.example:443")
        val nodes = result.bundle.getJSONArray("outbounds")
        assertEquals(0, result.problems)
        assertEquals(2, nodes.length())
        assertNotEquals(nodes.getJSONObject(0).getString("tag"), nodes.getJSONObject(1).getString("tag"))
        assertEquals("second", nodes.getJSONObject(1).getString("password"))
    }

    @Test fun restoreRecoveryUsesDatabaseAsCommitPoint() {
        assertEquals("before", restoreSettingsChoice("old", "old", "new"))
        assertEquals("after", restoreSettingsChoice("new", "old", "new"))
        assertThrows(IllegalStateException::class.java) { restoreSettingsChoice("unrelated", "old", "new") }
    }

    private fun checkCore(config: String) {
        val cli = System.getenv("NBOX_TEST_CORE") ?: return
        val temp = kotlin.io.path.createTempDirectory("nbox-policy-test").toFile()
        try {
            val file = File(temp, "config.json").apply { writeText(config) }
            val proc = ProcessBuilder(cli, "check", "-D", temp.path, "-c", file.path).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            assertEquals(output, 0, proc.waitFor())
        } finally { temp.deleteRecursively() }
    }
}

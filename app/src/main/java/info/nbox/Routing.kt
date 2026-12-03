package info.nbox

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

@Entity(tableName = "routing_rules")
internal data class RouteRule(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val name: String, val match: String, val expression: String,
    val action: String, val outbound: String = "", val enabled: Boolean = true,
    val position: Long = System.currentTimeMillis(),
    val extraConditions: String = "[]",
)

@Entity(tableName = "managed_rule_sets")
internal data class ManagedRuleSet(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val name: String, val label: String, val type: String, val source: String,
    val format: String, val interval: Long = 24, val enabled: Boolean = true,
) {
    fun coreTag(): String = "nbox-user-" + digest("$id\u0000$type\u0000$source\u0000$format")
}

internal data class RoutingState(val rules: List<RouteRule> = emptyList(), val sets: List<ManagedRuleSet> = emptyList())

@Dao
internal interface RoutingDao {
    @Query("SELECT * FROM routing_rules ORDER BY position, id")
    fun ruleFlow(): Flow<List<RouteRule>>
    @Query("SELECT * FROM managed_rule_sets ORDER BY name COLLATE NOCASE, id")
    fun setFlow(): Flow<List<ManagedRuleSet>>
    @Query("SELECT * FROM routing_rules ORDER BY position, id")
    suspend fun rules(): List<RouteRule>
    @Query("SELECT * FROM managed_rule_sets ORDER BY name COLLATE NOCASE, id")
    suspend fun sets(): List<ManagedRuleSet>
    @Query("DELETE FROM routing_rules")
    suspend fun clearRules()
    @Query("DELETE FROM managed_rule_sets")
    suspend fun clearSets()
    @Upsert suspend fun put(rule: RouteRule)
    @Upsert suspend fun put(set: ManagedRuleSet)
    @Delete suspend fun remove(rule: RouteRule)
    @Delete suspend fun remove(set: ManagedRuleSet)
    @Transaction suspend fun removeUnreferenced(set: ManagedRuleSet) {
        require(rules().none { rule -> rule.conditions().any { it.match == "rule_set" && it.expression == set.id } })
        remove(set)
    }
    @Transaction suspend fun snapshot(): RoutingState = RoutingState(rules(), sets())
    @Transaction suspend fun swap(a: RouteRule, b: RouteRule) {
        if (a.id == b.id) return
        val ordered = rules()
        val i = ordered.indexOfFirst { it.id == a.id }
        val j = ordered.indexOfFirst { it.id == b.id }
        require(i >= 0 && j >= 0)
        val arrangement = ordered.toMutableList()
        arrangement[i] = ordered[j]
        arrangement[j] = ordered[i]
        arrangement.forEachIndexed { index, r -> put(r.copy(position = index.toLong())) }
    }
}

internal val routeMatches get() = listOf(
    "domain" to term(R.string.nx_608380e3d9f5), "domain_suffix" to term(R.string.nx_ca91837b8776), "domain_keyword" to term(R.string.nx_bbd7d6475ec8),
    "domain_regex" to term(R.string.nx_30511fe53b43), "ip_cidr" to term(R.string.nx_57e8da4b130c), "source_ip_cidr" to term(R.string.nx_e9642a5692dc),
    "port" to term(R.string.nx_e71ac32b544b), "source_port" to term(R.string.source_port), "port_range" to term(R.string.nx_844bab885908), "source_port_range" to term(R.string.source_port_range), "network" to term(R.string.nx_15fa47c70990),
    "protocol" to term(R.string.nx_ab2f31f30acf), "package_name" to term(R.string.nx_ad6016ea6b66), "rule_set" to term(R.string.nx_dd373f784880)
)
internal val routeActions get() = listOf("proxy" to term(R.string.nx_5e84ea61e838), "direct" to term(R.string.nx_b06325c5660f), "reject" to term(R.string.nx_136de7a8c46f), "node" to term(R.string.nx_1972ed11ce18))
internal const val SELECTED_OUTBOUND = "__nbox_active_proxy__"

internal data class MatchCondition(val match: String, val expression: String)

internal fun RouteRule.conditions(): List<MatchCondition> = buildList {
    add(MatchCondition(match, expression))
    val extra = JSONArray(extraConditions)
    for (i in 0 until extra.length()) extra.getJSONObject(i).let {
        add(MatchCondition(it.getString("match"), it.getString("expression")))
    }
}

internal fun RouteRule.withConditions(conditions: List<MatchCondition>): RouteRule {
    require(conditions.size in 1..16)
    val first = conditions.first()
    return copy(match = first.match, expression = first.expression,
        extraConditions = JSONArray(conditions.drop(1).map {
            JSONObject().put("match", it.match).put("expression", it.expression)
        }).toString())
}

private fun encodeMatch(condition: MatchCondition, sets: Map<String, ManagedRuleSet>): JSONObject? {
    require(condition.match in setOf("domain", "domain_suffix", "domain_keyword", "domain_regex",
        "ip_cidr", "source_ip_cidr", "port", "port_range", "source_port", "source_port_range", "network", "protocol", "package_name", "rule_set"))
    val out = JSONObject()
    if (condition.match == "rule_set") {
        val set = sets[condition.expression] ?: return null
        if (!set.enabled) return null
        out.put("rule_set", JSONArray(listOf(set.coreTag())))
    } else {
        val values = if (condition.match == "domain_regex") condition.expression.lineSequence().map(String::trim)
            .filter(String::isNotEmpty).toList() else condition.expression.split(',', '\n').map(String::trim).filter(String::isNotEmpty)
        require(values.isNotEmpty() && values.size <= 256)
        val encoded: List<Any> = when (condition.match) {
            "port", "source_port" -> values.map { it.toInt().also { n -> require(n in 1..65535) } }
            "port_range", "source_port_range" -> values.map {
                val pair = it.replace('-', ':').split(':')
                require(pair.size == 2 && pair.any(String::isNotBlank))
                val min = (pair[0].takeIf(String::isNotBlank)?.toInt() ?: 1).also { n -> require(n in 1..65535) }
                val max = (pair[1].takeIf(String::isNotBlank)?.toInt() ?: 65535).also { n -> require(n in min..65535) }
                "$min:$max"
            }
            "network" -> values.map { it.lowercase(java.util.Locale.ROOT).also { n -> require(n in setOf("tcp", "udp")) } }
            else -> values
        }
        out.put(condition.match, JSONArray(encoded))
    }
    return out
}

internal fun encodeRouteRule(rule: RouteRule, sets: Map<String, ManagedRuleSet>): JSONObject? {
    require(rule.name.isNotBlank() && rule.action in setOf("proxy", "direct", "reject", "node"))
    val conditions = rule.conditions()
    val matches = conditions.map { encodeMatch(it, sets) ?: return null }
    val out = if (matches.size == 1) matches[0]
        else JSONObject().put("type", "logical").put("mode", "and").put("rules", JSONArray(matches))
    when (rule.action) {
        "reject" -> out.put("action", "reject")
        "direct" -> out.put("action", "route").put("outbound", "direct")
        "proxy" -> out.put("action", "route").put("outbound", SELECTED_OUTBOUND)
        "node" -> out.put("action", "route").put("outbound", rule.outbound.also { require(it.isNotBlank()) })
            .put("_nbox_pinned_node", true)
    }
    return out
}

/** Ask the installed official core to validate the rule before saving it. */
internal fun checkRoutingRuleForSave(rule: RouteRule, sets: Map<String, ManagedRuleSet>) {
    val encoded = requireNotNull(encodeRouteRule(rule, sets))
    if (rule.action == "node") {
        requireNotNull(HopRef.read(rule.outbound))
        encoded.put("outbound", "direct")
        encoded.remove("_nbox_pinned_node")
    } else if (rule.action == "proxy") encoded.put("outbound", "direct")
    val selectedSets = rule.conditions().filter { it.match == "rule_set" }
        .map { requireNotNull(sets[it.expression]) }.distinctBy { it.id }
    val preview = JSONObject(generateBuiltInConfig(Settings(mode = "proxy"), RoutingState(sets = selectedSets)) { error("No preset") })
    preview.getJSONObject("route").getJSONArray("rules").put(encoded)
    io.nekohasekai.libbox.Libbox.checkConfig(preview.toString())
}

internal fun encodeRuleSet(set: ManagedRuleSet): JSONObject {
    require(set.name.isNotBlank() && set.label.isNotBlank() && set.source.isNotBlank())
    require(set.type in setOf("local", "remote") && set.format in setOf("binary", "source"))
    val base = JSONObject().put("type", set.type).put("tag", set.coreTag()).put("format", set.format)
    if (set.type == "local") return base.put("path", set.source)
    val target = requireNotNull(set.source.toHttpUrlOrNull())
    require(target.encodedUsername.isEmpty() && target.encodedPassword.isEmpty() && target.fragment == null)
    require(set.interval in 1..720)
    return base.put("url", target.toString()).put("update_interval", "${set.interval}h")
}

internal fun applyRouteChoices(cfg: JSONObject, active: String?, tags: Set<String>, direct: String,
    resolve: (HopRef) -> String = { error("The referenced routing node is unavailable") }) {
    fun pinned(value: String): String {
        if (value in tags) return value
        return resolve(requireNotNull(HopRef.read(value)))
    }
    val route = cfg.getJSONObject("route")
    val defaultMode = route.optString("_nbox_default", "proxy")
    val defaultNode = route.optString("_nbox_default_node")
    route.remove("_nbox_default")
    route.remove("_nbox_default_node")
    when (defaultMode) {
        "direct" -> route.put("final", direct)
        "node" -> {
            route.put("final", pinned(defaultNode))
        }
        "reject" -> route.getJSONArray("rules").put(JSONObject().put("action", "reject"))
        "proxy" -> Unit
        else -> error("Unknown default route")
    }
    val items = route.getJSONArray("rules")
    for (i in 0 until items.length()) {
        val item = items.getJSONObject(i)
        val pinned = item.optBoolean("_nbox_pinned_node")
        item.remove("_nbox_pinned_node")
        val old = item.optString("outbound")
        if (pinned) item.put("outbound", pinned(old))
        else when (old) {
            "direct" -> item.put("outbound", direct)
            SELECTED_OUTBOUND -> item.put("outbound", active ?: direct)
        }
    }
}

private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

package info.nbox

import org.json.JSONArray
import org.json.JSONObject

private val nodeKinds = listOf("outbounds", "endpoints")

private fun subscriptionEntries(config: JSONObject): List<Pair<String, JSONObject>> =
    nodeKinds.flatMap { kind ->
        val rows = config.optJSONArray(kind) ?: return@flatMap emptyList()
        (0 until rows.length()).map { kind to rows.getJSONObject(it) }
    }

private fun subscriptionBundle(entries: List<Pair<String, JSONObject>>): JSONObject = JSONObject().apply {
    for (kind in nodeKinds) {
        val values = entries.filter { it.first == kind }.map { it.second }
        if (values.isNotEmpty()) put(kind, JSONArray(values))
    }
}

/** Verify whole successful inputs once. Only bisect a failed input, keeping native dependencies. */
internal fun isolateUnsupportedNodes(input: SubscriptionInput, validate: (JSONObject) -> Unit): SubscriptionInput {
    try {
        validate(input.bundle)
        return input
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
    }
    val entries = subscriptionEntries(input.bundle)
    val byTag = entries.associate { it.second.getString("tag") to it.second }
    val targets = entries.map { it.second }.filter { it.getString("type") !in setOf("direct", "block", "dns", "reject") }
        .map { it.getString("tag") }
    val surviving = linkedSetOf<String>()
    var budget = 128
    fun withDependencies(roots: List<String>): Set<String> {
        val included = linkedSetOf<String>()
        val pending = java.util.ArrayDeque(roots)
        while (pending.isNotEmpty()) {
            val tag = pending.removeFirst()
            if (!included.add(tag)) continue
            val entry = byTag[tag] ?: continue
            for (key in listOf("detour", "default")) entry.optString(key).takeIf(String::isNotBlank)?.let(pending::addLast)
            val dependencies = entry.optJSONArray("outbounds")
            if (dependencies != null) for (i in 0 until dependencies.length()) pending.addLast(dependencies.getString(i))
        }
        return included
    }
    fun walk(items: List<String>) {
        if (items.isEmpty()) return
        check(budget-- > 0) { "Too many unsupported subscription entries" }
        val included = withDependencies(items)
        val bundle = subscriptionBundle(entries.filter { it.second.getString("tag") in included })
        val valid = try { validate(bundle); true }
        catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            false
        }
        if (valid) surviving.addAll(items)
        else if (items.size > 1) {
            val at = items.size / 2
            walk(items.subList(0, at)); walk(items.subList(at, items.size))
        }
    }
    walk(targets)
    require(surviving.isNotEmpty()) { "No accepted nodes" }
    val included = withDependencies(surviving.toList())
    val result = subscriptionBundle(entries.filter { it.second.getString("tag") in included })
    validate(result)
    return SubscriptionInput(result, input.problems + (targets.size - surviving.size).coerceAtLeast(1))
}

internal fun keepSubscriptionOrderAndReferences(document: String, previous: NativeProfile?, required: Set<String>): String {
    if (previous == null) return document
    val fresh = subscriptionEntries(JSONObject(document))
    val old = subscriptionEntries(JSONObject(previous.document))
    val freshByTag = fresh.associateBy { it.second.getString("tag") }
    val ordered = linkedMapOf<String, Pair<String, JSONObject>>()
    // Keep the user's order for entries that survived; append new entries in provider order.
    for (entry in old) {
        val tag = entry.second.getString("tag")
        freshByTag[tag]?.let { ordered[tag] = it }
    }
    for (entry in fresh) ordered.putIfAbsent(entry.second.getString("tag"), entry)
    // Reject this refresh if an external route/chain would become dangling. Never overwrite
    // a successful previous snapshot just to accept a structurally incomplete replacement.
    require(required.all { it in ordered }) { "A referenced node is missing from the refreshed group" }
    return subscriptionBundle(ordered.values.toList()).toString()
}

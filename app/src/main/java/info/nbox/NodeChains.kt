package info.nbox

import org.json.JSONArray
import org.json.JSONObject

internal data class HopRef(val profile: String, val node: String) {
    fun token(): String = JSONObject().put("profile", profile).put("node", node).toString()
    companion object {
        fun read(text: String): HopRef? = text.takeIf(String::isNotBlank)?.let {
            val json = JSONObject(it)
            HopRef(json.getString("profile"), json.getString("node"))
        }
    }
}

internal fun NativeProfile.referencedHops(): List<HopRef> =
    listOfNotNull(HopRef.read(frontHop), HopRef.read(landingHop), HopRef.read(chainLanding))

internal data class HopChoice(val label: String, val ref: HopRef)

internal fun chainChoices(profiles: List<NativeProfile>, current: NativeProfile): List<HopChoice> =
    profiles.filter { !it.full && it.chainLanding.isEmpty() && it.id != current.id }.flatMap { profile ->
        profile.tags().map { tag -> HopChoice("${profile.name} · $tag", HopRef(profile.id, tag)) }
    }

private fun entries(bundle: JSONObject): List<Pair<String, JSONObject>> = listOf("outbounds", "endpoints").flatMap { kind ->
    val array = bundle.optJSONArray(kind) ?: return@flatMap emptyList()
    (0 until array.length()).map { kind to array.getJSONObject(it) }
}

internal fun outboundCopier(current: NativeProfile?, profiles: List<NativeProfile>, outs: JSONArray,
    endpoints: JSONArray, reserved: MutableSet<String>, useGroupPolicy: Boolean = true): (HopRef) -> String {
    data class CopyKey(val ref: HopRef, val front: String?)
    val byProfile = profiles.associateBy { it.id } + listOfNotNull(current).associateBy { it.id }
    val rawGroups = mutableMapOf<String, Map<String, Pair<String, JSONObject>>>()
    val copied = mutableMapOf<CopyKey, String>()
    val finals = mutableMapOf<HopRef, String>()
    val visiting = mutableSetOf<CopyKey>()
    fun raw(ref: HopRef, front: String? = null): String {
        val owner = requireNotNull(byProfile[ref.profile])
        require(!owner.full)
        if (owner.id == current?.id) {
            require(ref.node in owner.tags())
            return ref.node
        }
        val key = CopyKey(ref, front)
        copied[key]?.let { return it }
        check(visiting.add(key)) { "Circular outbound dependencies" }
        try {
            val bundle = rawGroups.getOrPut(owner.id) {
                entries(runtimeNodes(owner, profiles)).associateBy { it.second.getString("tag") }
            }
            val (kind, node) = requireNotNull(bundle[ref.node])
            val newName = generateSequence("nbox-hop-${owner.id}-${copied.size}") { "${it}_" }
                .first { reserved.add(it) }
            val copy = JSONObject(node.toString()).put("tag", newName)
            val localDetour = copy.optString("detour")
            val children = copy.optJSONArray("outbounds")
            if (localDetour.isNotBlank()) copy.put("detour", raw(HopRef(owner.id, localDetour), front))
            else if (children == null && front != null && copy.getString("type") !in setOf("direct", "dns", "block", "reject")) {
                copy.put("detour", front)
            }
            if (children != null) copy.put("outbounds", JSONArray((0 until children.length()).map {
                raw(HopRef(owner.id, children.getString(it)), front)
            }))
            copy.optString("default").takeIf(String::isNotBlank)?.let {
                copy.put("default", raw(HopRef(owner.id, it), front))
            }
            (if (kind == "endpoints") endpoints else outs).put(copy)
            copied[key] = newName
            return newName
        } finally { visiting.remove(key) }
    }
    return { ref ->
        if (!useGroupPolicy) raw(ref)
        else finals.getOrPut(ref) {
            val owner = requireNotNull(byProfile[ref.profile])
            require(ref.node in owner.tags())
            val front = if (owner.id == current?.id || owner.chainLanding.isNotEmpty()) null
                else HopRef.read(owner.frontHop)?.let { raw(it) }
            val node = raw(ref, front)
            val landing = HopRef.read(owner.landingHop)
            if (landing == null) node else standaloneLanding(landing, node, profiles, outs, endpoints, reserved)
        }
    }
}

internal fun standaloneLanding(ref: HopRef, front: String, profiles: List<NativeProfile>, outs: JSONArray,
    endpoints: JSONArray, reserved: MutableSet<String>): String {
    val source = profiles.first { it.id == ref.profile && it.chainLanding.isEmpty() }
    val node = editableNode(source, ref.node).raw
    require(node.optString("detour").isEmpty() && node.optJSONArray("outbounds") == null)
    require(node.getString("type") !in setOf("direct", "dns", "block", "reject"))
    val tag = generateSequence("nbox-chain-landing") { "${it}_" }.first { reserved.add(it) }
    val copy = JSONObject(node.toString()).put("tag", tag).put("detour", front)
    (if (node.getString("type") in setOf("wireguard", "tailscale")) endpoints else outs).put(copy)
    return tag
}

internal fun chainOutput(profile: NativeProfile, knownProfiles: List<NativeProfile>,
    selector: String, outs: JSONArray, endpoints: JSONArray, reserved: MutableSet<String>): String {
    val front = HopRef.read(profile.frontHop)
    val landing = HopRef.read(profile.landingHop)
    if (front == null && landing == null) return selector
    require(front == null || front != landing)
    val add = outboundCopier(profile, knownProfiles, outs, endpoints, reserved, useGroupPolicy = false)
    if (front != null) {
        val frontTag = add(front)
        val bundle = entries(JSONObject().put("outbounds", outs).put("endpoints", endpoints))
            .map { it.second }.associateBy { it.getString("tag") }
        val localTags = entries(JSONObject(profile.document)).map { it.second.getString("tag") }.toSet()
        fun addToLeaf(tag: String, path: Set<String>) {
            require(tag !in path && tag in localTags) { "Circular group chain" }
            val node = requireNotNull(bundle[tag])
            val type = node.getString("type")
            if (type in setOf("direct", "dns", "block", "reject")) return
            val detour = node.optString("detour")
            val candidates = node.optJSONArray("outbounds")
            if (candidates != null) {
                for (i in 0 until candidates.length()) addToLeaf(candidates.getString(i), path + tag)
            } else if (detour.isEmpty()) node.put("detour", frontTag)
            else if (detour != frontTag) addToLeaf(detour, path + tag)
        }
        for (node in profile.tags()) addToLeaf(node, emptySet())
    }
    if (landing == null) return selector
    return standaloneLanding(landing, selector, knownProfiles, outs, endpoints, reserved)
}

internal fun changeNodeOrder(profile: NativeProfile, tag: String, step: Int): NativeProfile {
    require(step in setOf(-1, 1))
    val doc = JSONObject(profile.document)
    for (kind in listOf("outbounds", "endpoints")) {
        val nodes = doc.optJSONArray(kind) ?: continue
        val index = (0 until nodes.length()).firstOrNull { nodes.getJSONObject(it).getString("tag") == tag } ?: continue
        val next = index + step
        if (next !in 0 until nodes.length()) return profile
        val row = nodes.getJSONObject(index)
        nodes.put(index, nodes.getJSONObject(next))
        nodes.put(next, row)
        return profile.copy(document = doc.toString())
    }
    error("Node unavailable")
}

internal fun removeNativeNode(profile: NativeProfile, tag: String): NativeProfile {
    require(profile.tags().size > 1 && tag in profile.tags())
    val doc = JSONObject(profile.document)
    for ((_, node) in entries(doc)) {
        if (node.optString("tag") == tag) continue
        val choices = node.optJSONArray("outbounds")
        require(node.optString("detour") != tag && node.optString("default") != tag &&
            (choices == null || (0 until choices.length()).none { choices.getString(it) == tag }))
    }
    for (kind in listOf("outbounds", "endpoints")) {
        val nodes = doc.optJSONArray(kind) ?: continue
        val rest = (0 until nodes.length()).map(nodes::getJSONObject).filter { it.getString("tag") != tag }
        if (rest.isEmpty()) doc.remove(kind) else doc.put(kind, JSONArray(rest))
    }
    return profile.copy(document = doc.toString())
}

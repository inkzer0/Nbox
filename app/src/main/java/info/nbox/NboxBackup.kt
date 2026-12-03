package info.nbox

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import androidx.datastore.preferences.core.*
import androidx.room.withTransaction
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private const val FORMAT = "Nbox Android configuration backup"
private const val VERSION = 1
private const val MAX_MANIFEST = 24L * 1024 * 1024
private const val MAX_BLOB = 32L * 1024 * 1024
private const val MAX_ARCHIVE = 128L * 1024 * 1024
private const val MAX_ARCHIVE_ENTRIES = 250
private const val MAX_ARCHIVE_ROWS = 2000
private val uuidFormat = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
private val assetFormat = Regex("assets/[0-9a-fA-F-]{36}\\.(srs|json)")

private val strings = listOf(profileKey, nodeKey, modeKey, appearanceKey, remoteDnsKey, directDnsKey, dnsStrategyKey,
    fakeIp4Key, fakeIp6Key, vpnOptionsKey, clashTokenKey, directDnsStrategyKey, serverDnsStrategyKey,
    defaultRouteKey, defaultRouteNodeKey, probeUrlKey, logLevelKey)
private val booleans = listOf(dynamicKey, cacheKey, fakeIpKey, blockQuicKey, blockAdsKey, autoStartKey, clashEnabledKey, dnsRouteLinkKey, sniffKey,
    autoOnOpenKey, notifyGroupKey, notifyDirectKey, recordNodeKey, showServerKey)
private val stringSets = listOf(presetRoutesKey)

private data class Archive(
    val profiles: List<NativeProfile>, val subscriptions: List<SubscriptionSource>, val routing: RoutingState,
)

private val restoreLock = Mutex()
private fun restoreJournal(context: Context) = AtomicFile(File(context.filesDir, "nbox-restore-progress.json"))
internal fun restorePending(context: Context): Boolean {
    val file = restoreJournal(context).baseFile
    return file.exists() || File(file.path + ".bak").exists()
}

private fun archiveWith(db: ProfilesDatabase) = suspend {
    Archive(db.profiles().allProfiles(), db.profiles().allSources(), db.routing().snapshot())
}
private fun Archive.digest(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun add(type: String, value: Any?) {
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        digest.update("$type:${bytes.size}:".toByteArray(Charsets.UTF_8)); digest.update(bytes)
    }
    profiles.sortedBy { it.id }.forEach { add("profile", it) }
    subscriptions.sortedBy { it.id }.forEach { add("subscription", it) }
    routing.sets.sortedBy { it.id }.forEach { add("set", it) }
    routing.rules.sortedBy { it.id }.forEach { add("rule", it) }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun prefRecord(prefs: Preferences): JSONObject = JSONObject().apply {
    prefs[clashPortKey]?.let { put(clashPortKey.name, it) }
    for (key in strings) prefs[key]?.let { put(key.name, it) }
    for (key in booleans) prefs[key]?.let { put(key.name, it) }
    for (key in stringSets) prefs[key]?.let { put(key.name, JSONArray(it.sorted())) }
}

private fun prefsFromRecord(record: JSONObject): Preferences = mutablePreferencesOf().apply {
    if (record.has(clashPortKey.name)) this[clashPortKey] = record.getInt(clashPortKey.name)
    for (key in strings) if (record.has(key.name)) this[key] = record.getString(key.name)
    for (key in booleans) if (record.has(key.name)) this[key] = record.getBoolean(key.name)
    for (key in stringSets) if (record.has(key.name)) {
        val rows = record.getJSONArray(key.name)
        this[key] = (0 until rows.length()).map(rows::getString).toSet()
    }
}.toPreferences()

private fun saveRestoreJournal(context: Context, value: JSONObject) {
    val file = restoreJournal(context)
    val out = file.startWrite()
    try {
        out.write(value.toString().toByteArray(Charsets.UTF_8))
        file.finishWrite(out)
    } catch (failure: Throwable) {
        file.failWrite(out)
        throw failure
    }
}

internal fun restoreSettingsChoice(actual: String, before: String, after: String): String = when (actual) {
    after -> "after"
    before -> "before"
    else -> error("The profile database has changed since the interrupted restore")
}

internal suspend fun recoverInterruptedRestore(context: Context) = restoreLock.withLock {
    recoverRestoreLocked(context)
}

private suspend fun recoverRestoreLocked(context: Context) {
    if (!restorePending(context)) return
    val log = restoreJournal(context).openRead().bufferedReader().use { JSONObject(it.readText()) }
    val database = ProfilesDatabase.get(context)
    val actual = database.withTransaction { archiveWith(database)() }
    val choice = restoreSettingsChoice(actual.digest(), log.getString("beforeDb"), log.getString("afterDb"))
    val prefs = prefsFromRecord(log.getJSONObject(choice))
    context.settings.updateData { prefs }
    if (choice == "after") {
        clearSavedConnections(context)
        val beforeIds = log.getJSONArray("previousSources")
        val activeIds = actual.subscriptions.map { it.id }.toSet()
        for (i in 0 until beforeIds.length()) if (beforeIds.getString(i) !in activeIds)
            SubscriptionSchedule.cancel(context, beforeIds.getString(i))
        for (sub in actual.subscriptions) SubscriptionSchedule.apply(context, sub)
    }
    restoreJournal(context).delete()
}

internal suspend fun writeBackup(context: Context, target: Uri) {
    val database = ProfilesDatabase.get(context)
    val archive = database.withTransaction {
        Archive(database.profiles().allProfiles(), database.profiles().allSources(), database.routing().snapshot())
    }
    val settings = prefRecord(context.settings.data.first())
    require(listOf(archive.profiles, archive.subscriptions, archive.routing.rules, archive.routing.sets)
        .all { it.size <= MAX_ARCHIVE_ROWS })
    val assets = linkedMapOf<String, File>()
    val rulesDirectory = File(context.filesDir, "user-rules").canonicalFile
    val sets = archive.routing.sets.map { set ->
        val payload = if (set.type == "local") {
            val stored = File(set.source).canonicalFile
            check(stored.parentFile == rulesDirectory && stored.isFile)
            val handle = "assets/${set.id}.${if (set.format == "binary") "srs" else "json"}"
            require(assetFormat.matches(handle))
            assets[handle] = stored
            handle
        } else set.source
        JSONObject().put("id", set.id).put("name", set.name).put("label", set.label).put("type", set.type)
            .put("source", payload).put("format", set.format).put("interval", set.interval).put("enabled", set.enabled)
    }
    val root = JSONObject().put("format", FORMAT).put("version", VERSION).put("settings", settings)
        .put("profiles", JSONArray(archive.profiles.map {
            JSONObject().put("id", it.id).put("name", it.name).put("document", it.document)
                .put("full", it.full).put("createdAt", it.createdAt)
                .put("groupPosition", it.groupPosition).put("frontHop", it.frontHop).put("landingHop", it.landingHop).put("useSelector", it.useSelector).put("chainLanding", it.chainLanding)
        })).put("subscriptions", JSONArray(archive.subscriptions.map {
            JSONObject().put("id", it.id).put("url", it.url).put("userAgent", it.userAgent)
                .put("connectedOnly", it.connectedOnly).put("autoHours", it.autoHours).put("lastRefresh", it.lastRefresh).put("sha256Pin", it.sha256Pin).put("downloadMode", it.downloadMode).put("deduplicate", it.deduplicate).put("allowUntrusted", it.allowUntrusted)
                .put("upload", it.upload ?: JSONObject.NULL).put("download", it.download ?: JSONObject.NULL)
                .put("total", it.total ?: JSONObject.NULL).put("expiresAt", it.expiresAt ?: JSONObject.NULL)
        })).put("rules", JSONArray(archive.routing.rules.map {
            JSONObject().put("id", it.id).put("name", it.name).put("match", it.match).put("expression", it.expression)
                .put("action", it.action).put("outbound", it.outbound).put("enabled", it.enabled).put("position", it.position)
                .put("extra", it.extraConditions)
        })).put("sets", JSONArray(sets))
    val encoded = root.toString().toByteArray(Charsets.UTF_8)
    require(encoded.size <= MAX_MANIFEST)
    require(assets.size < MAX_ARCHIVE_ENTRIES && assets.values.all { it.length() in 1..MAX_BLOB } &&
        assets.values.sumOf(File::length) + encoded.size <= MAX_ARCHIVE)
    ZipOutputStream(requireNotNull(context.contentResolver.openOutputStream(target, "wt"))).use { zip ->
        zip.putNextEntry(ZipEntry("manifest.json")); zip.write(encoded); zip.closeEntry()
        for ((name, file) in assets) {
            zip.putNextEntry(ZipEntry(name))
            file.inputStream().use { copyLimited(it, zip, MAX_BLOB) }
            zip.closeEntry()
        }
    }
}

/** Restore only Nbox 2.x's own format; never extract file-provided paths to the app directory. */
internal suspend fun restoreBackup(context: Context, source: Uri) = restoreLock.withLock {
    recoverRestoreLocked(context)
    check(TunnelService.state(context).phase in setOf("stopped", "error"))
    val rootDir = File(context.filesDir, "user-rules").apply { check(isDirectory || mkdirs()) }
    val stage = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "restore-").toFile()
    val copied = mutableListOf<File>()
    var committed = false
    try {
        lateinit var manifest: JSONObject
        val entries = mutableMapOf<String, File>()
        ZipInputStream(requireNotNull(context.contentResolver.openInputStream(source))).use { zip ->
            var total = 0L
            val names = mutableSetOf<String>()
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                require(!entry.isDirectory && names.add(name) && names.size <= MAX_ARCHIVE_ENTRIES)
                require(name == "manifest.json" || assetFormat.matches(name))
                val temp = File(stage, UUID.randomUUID().toString())
                val limit = minOf(if (name == "manifest.json") MAX_MANIFEST else MAX_BLOB, MAX_ARCHIVE - total)
                total += temp.outputStream().use { copyLimited(zip, it, limit) }
                if (name == "manifest.json") manifest = JSONObject(temp.readText()) else entries[name] = temp
                zip.closeEntry()
            }
        }
        require(manifest.getString("format") == FORMAT && manifest.getInt("version") == VERSION)
        fun <T> array(key: String, read: (JSONObject) -> T): List<T> {
            val rows = manifest.getJSONArray(key)
            require(rows.length() <= MAX_ARCHIVE_ROWS)
            return (0 until rows.length()).map { read(rows.getJSONObject(it)) }
        }
        fun JSONObject.id() = getString("id").also { require(uuidFormat.matches(it)) }
        fun JSONObject.optionalNumber(key: String) = if (isNull(key)) null else getLong(key).also { require(it >= 0) }
        val profiles = array("profiles") {
            val doc = it.getString("document")
            val full = it.getBoolean("full")
            if (full || doc != "{}") require(parseNativeProfile(doc).full == full)
            NativeProfile(it.id(), it.getString("name"), doc, full, it.getLong("createdAt"),
                it.optLong("groupPosition", it.getLong("createdAt")), it.optString("frontHop"), it.optString("landingHop"), it.optBoolean("useSelector", true), it.optString("chainLanding"))
        }
        val ids = profiles.map { it.id }.toSet()
        require(ids.size == profiles.size)
        for (item in profiles) for (hop in item.referencedHops()) {
            require(hop.profile != item.id && profiles.any { it.id == hop.profile && !it.full &&
                it.chainLanding.isBlank() && hop.node in it.tags() })
        }
        val subscriptions = array("subscriptions") {
            val id = it.id()
            require(profiles.any { row -> row.id == id && !row.full })
            val original = it.getString("url")
            val url = requireNotNull(original.toHttpUrlOrNull())
            val pin = it.optString("sha256Pin")
            val untrusted = it.optBoolean("allowUntrusted")
            validateSubscriptionAuthority(url, pin, untrusted)
            val agent = it.getString("userAgent")
            require(agent.length <= 256 && agent.all { c -> c.code in 32..126 })
            val interval = it.getLong("autoHours")
            require(interval == 0L || interval in 1L..720L)
            val mode = it.optString("downloadMode", "auto")
            require(mode in setOf("auto", "direct", "proxy"))
            SubscriptionSource(id, url.toString(), agent, it.getBoolean("connectedOnly"), interval,
                it.getLong("lastRefresh"), it.optionalNumber("upload"), it.optionalNumber("download"),
                it.optionalNumber("total"), it.optionalNumber("expiresAt"), pin, mode, it.optBoolean("deduplicate", true), untrusted)
        }
        require(subscriptions.map { it.id }.distinct().size == subscriptions.size)
        val sets = array("sets") {
            val type = it.getString("type")
            val format = it.getString("format")
            val id = it.id()
            val src = it.getString("source")
            val path = if (type == "local") {
                val exact = "assets/$id.${if (format == "binary") "srs" else "json"}"
                require(src == exact)
                val template = requireNotNull(entries.remove(src))
                val fresh = File(rootDir, UUID.randomUUID().toString() + if (format == "binary") ".srs" else ".json")
                copied.add(fresh)
                template.copyTo(fresh)
                fresh.path
            } else src
            ManagedRuleSet(id, it.getString("name"), it.getString("label"), type, path,
                format, it.getLong("interval"), it.getBoolean("enabled")).also { row -> encodeRuleSet(row) }
        }
        require(sets.map { it.label }.distinct().size == sets.size)
        val bySet = sets.associate { it.id to it.copy(enabled = true) }
        require(bySet.size == sets.size && entries.isEmpty())
        val rules = array("rules") {
            val rule = RouteRule(it.id(), it.getString("name"), it.getString("match"), it.getString("expression"),
                it.getString("action"), it.getString("outbound"), it.getBoolean("enabled"), it.getLong("position"), it.getString("extra"))
            // Turning a rule set off suspends its rules at runtime. Preserve that state
            // while still requiring those references to resolve in the restored archive.
            if (rule.enabled) require(encodeRouteRule(rule, bySet) != null)
            rule
        }
        require(rules.map { it.id }.distinct().size == rules.size)
        val options = manifest.getJSONObject("settings")
        val replacement = mutablePreferencesOf()
        for (key in strings) if (options.has(key.name)) replacement[key] = options.getString(key.name)
        for (key in booleans) if (options.has(key.name)) replacement[key] = options.getBoolean(key.name)
        for (key in stringSets) if (options.has(key.name)) {
            val values = options.getJSONArray(key.name)
            replacement[key] = (0 until values.length()).map(values::getString).toSet()
        }
        require(replacement[modeKey] == null || replacement[modeKey] in setOf("vpn", "proxy"))
        require(replacement[appearanceKey] == null || replacement[appearanceKey] in setOf("system", "light", "dark", "black"))
        replacement[remoteDnsKey]?.let { dnsServer(it, false) }
        replacement[directDnsKey]?.let { dnsServer(it, true) }
        replacement[fakeIp4Key]?.let { checkFakePrefix(it, false) }
        replacement[fakeIp6Key]?.let { checkFakePrefix(it, true) }
        replacement[probeUrlKey]?.let(::checkedProbeUrl)
        replacement[vpnOptionsKey]?.let { userInbounds("vpn", VpnOptions.fromJson(it)) }
        if (options.has(clashPortKey.name)) {
            replacement[clashPortKey] = options.getInt(clashPortKey.name).also {
                require(it in 1..65535 && it != VpnOptions.fromJson(replacement[vpnOptionsKey].orEmpty()).localPort)
            }
        }
        replacement[logLevelKey]?.let { require(it in coreLogLevels) }
        if (replacement[clashEnabledKey] == true) {
            val token = replacement[clashTokenKey].orEmpty()
            require(isValidClashSecret(token))
        }
        fun checkTarget(token: String) {
            val ref = requireNotNull(HopRef.read(token))
            require(profiles.any { it.id == ref.profile && ref.node in it.tags() })
        }
        rules.filter { it.action == "node" }.forEach { checkTarget(it.outbound) }
        if (replacement[defaultRouteKey] == "node") checkTarget(replacement[defaultRouteNodeKey].orEmpty())
        val chosen = profiles.firstOrNull { it.id == replacement[profileKey] }
        if (chosen == null || (!chosen.full && chosen.tags().isEmpty())) {
            replacement.remove(profileKey); replacement.remove(nodeKey)
        } else if (!chosen.full && replacement[nodeKey] !in chosen.tags()) replacement[nodeKey] = chosen.tags().first()

        val database = ProfilesDatabase.get(context)
        check(TunnelService.state(context).phase in setOf("stopped", "error"))
        // Write a recovery record before changing either store. Room remains the commit point.
        // On next launch, select the settings that match the committed database, not the stale runtime.
        val previous = database.withTransaction { archiveWith(database)() }
        val after = Archive(profiles, subscriptions, RoutingState(rules, sets))
        val log = JSONObject().put("beforeDb", previous.digest()).put("afterDb", after.digest())
            .put("before", prefRecord(context.settings.data.first())).put("after", prefRecord(replacement))
            .put("previousSources", JSONArray(previous.subscriptions.map { it.id }))
        withContext(NonCancellable) {
            saveRestoreJournal(context, log)
            try {
                database.withTransaction {
                    check(archiveWith(database)().digest() == previous.digest())
                    database.routing().clearRules()
                    database.routing().clearSets()
                    database.profiles().clearProfiles()
                    for (profile in profiles) database.profiles().add(profile)
                    for (sub in subscriptions) database.profiles().addSource(sub)
                    for (set in sets) database.routing().put(set)
                    for (rule in rules) database.routing().put(rule)
                    context.settings.updateData { replacement.toPreferences() }
                }
                committed = true
            } catch (failure: Exception) {
                runCatching { recoverRestoreLocked(context) }.onFailure(failure::addSuppressed)
                throw failure
            }
            recoverRestoreLocked(context)
        }
    } finally {
        if (!committed && !restorePending(context)) copied.forEach { it.delete() }
        stage.deleteRecursively()
    }
}

private fun copyLimited(input: InputStream, output: OutputStream, limit: Long): Long {
    var total = 0L
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        require(total <= limit)
        output.write(buffer, 0, count)
    }
    return total
}

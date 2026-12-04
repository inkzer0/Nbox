package info.nbox

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID

/** Stores native sing-box JSON as the source of truth; no protocol Bean or unknown-field rewrite. */
@Entity(tableName = "native_profiles")
internal data class NativeProfile(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val name: String,
    val document: String,
    val full: Boolean,
    val createdAt: Long = System.currentTimeMillis(),
    val groupPosition: Long = createdAt, val frontHop: String = "", val landingHop: String = "",
    val useSelector: Boolean = true,
    val chainLanding: String = "",
)

@Entity(tableName = "subscription_sources", foreignKeys = [ForeignKey(
    entity = NativeProfile::class, parentColumns = ["id"], childColumns = ["id"], onDelete = ForeignKey.CASCADE
)])
internal data class SubscriptionSource(
    @PrimaryKey val id: String,
    val url: String,
    val userAgent: String,
    val connectedOnly: Boolean,
    val autoHours: Long = 0,
    val lastRefresh: Long = 0,
    val upload: Long? = null,
    val download: Long? = null,
    val total: Long? = null,
    val expiresAt: Long? = null,
    val sha256Pin: String = "",
    val downloadMode: String = "auto",
    val deduplicate: Boolean = true,
    val allowUntrusted: Boolean = false,
)

@Dao
internal interface NativeProfileDao {
    @Query("SELECT * FROM native_profiles ORDER BY groupPosition DESC, createdAt DESC, id")
    fun profiles(): Flow<List<NativeProfile>>

    @Query("SELECT * FROM native_profiles")
    suspend fun allProfiles(): List<NativeProfile>

    @Query("SELECT * FROM subscription_sources")
    suspend fun allSources(): List<SubscriptionSource>

    @Query("DELETE FROM native_profiles")
    suspend fun clearProfiles()

    @Insert
    suspend fun add(value: NativeProfile)

    @Query("SELECT * FROM subscription_sources")
    fun sources(): Flow<List<SubscriptionSource>>

    @Query("SELECT * FROM subscription_sources WHERE id = :id")
    suspend fun source(id: String): SubscriptionSource?

    @Query("SELECT * FROM native_profiles WHERE id = :id")
    suspend fun profile(id: String): NativeProfile?

    @Insert
    suspend fun addSource(value: SubscriptionSource)

    @Update
    suspend fun update(value: NativeProfile): Int

    @Query("UPDATE native_profiles SET document = :replacement WHERE id = :id AND document = :expected")
    suspend fun replaceNodeDocument(id: String, expected: String, replacement: String): Int

    @Update
    suspend fun updateSource(value: SubscriptionSource): Int

    @Transaction
    suspend fun addSubscription(profile: NativeProfile, source: SubscriptionSource) {
        add(profile)
        addSource(source)
    }

    @Transaction
    suspend fun replaceSubscription(profile: NativeProfile, source: SubscriptionSource, expected: SubscriptionSource,
        expectedProfile: NativeProfile) {
        check(this.source(source.id) == expected && this.profile(profile.id) == expectedProfile) {
            "Subscription or node group changed while downloading"
        }
        check(update(profile) == 1 && updateSource(source) == 1)
    }

    @Query("UPDATE native_profiles SET name = :name WHERE id = :id")
    suspend fun setName(id: String, name: String): Int

    @Transaction
    suspend fun editSubscription(source: SubscriptionSource, expected: SubscriptionSource, name: String) {
        check(this.source(source.id) == expected)
        check(updateSource(source) == 1 && setName(source.id, name) == 1)
    }

    @Query("UPDATE native_profiles SET name = :name, frontHop = :front, landingHop = :landing, useSelector = :selector WHERE id = :id")
    suspend fun editGroup(id: String, name: String, front: String, landing: String, selector: Boolean): Int
    @Query("UPDATE native_profiles SET groupPosition = :position WHERE id = :id")
    suspend fun setPosition(id: String, position: Long)
    @Transaction suspend fun reorder(first: String, second: String) {
        val all = allProfiles().sortedWith(compareByDescending<NativeProfile> { it.groupPosition }.thenByDescending { it.createdAt }.thenBy { it.id })
        val a = all.indexOfFirst { it.id == first }
        val b = all.indexOfFirst { it.id == second }
        require(a >= 0 && b >= 0)
        val list = all.toMutableList()
        list[a] = all[b]; list[b] = all[a]
        list.forEachIndexed { i, group -> setPosition(group.id, (list.size - i).toLong()) }
    }
    @Delete
    suspend fun remove(value: NativeProfile)
    @Transaction suspend fun removeGroup(value: NativeProfile) {
        require(allProfiles().none {
            it.id != value.id && it.referencedHops().any { hop -> hop.profile == value.id }
        })
        remove(value)
    }
}

@Database(entities = [NativeProfile::class, SubscriptionSource::class, RouteRule::class, ManagedRuleSet::class], version = 3, exportSchema = true)
internal abstract class ProfilesDatabase : RoomDatabase() {
    abstract fun profiles(): NativeProfileDao
    abstract fun routing(): RoutingDao

    companion object {
        @Volatile private var instance: ProfilesDatabase? = null
        private val migrateFromV1 = object : Migration(1, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE native_profiles ADD COLUMN groupPosition INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE native_profiles SET groupPosition = createdAt")
                db.execSQL("ALTER TABLE native_profiles ADD COLUMN frontHop TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE native_profiles ADD COLUMN landingHop TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE native_profiles ADD COLUMN useSelector INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE native_profiles ADD COLUMN chainLanding TEXT NOT NULL DEFAULT ''")
                db.execSQL("""
                    CREATE TABLE subscription_sources (
                        id TEXT NOT NULL PRIMARY KEY, url TEXT NOT NULL, userAgent TEXT NOT NULL,
                        connectedOnly INTEGER NOT NULL, autoHours INTEGER NOT NULL, lastRefresh INTEGER NOT NULL,
                        upload INTEGER, download INTEGER, total INTEGER, expiresAt INTEGER,
                        sha256Pin TEXT NOT NULL, downloadMode TEXT NOT NULL, deduplicate INTEGER NOT NULL,
                        allowUntrusted INTEGER NOT NULL,
                        FOREIGN KEY (id) REFERENCES native_profiles (id) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE routing_rules (
                        id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, `match` TEXT NOT NULL,
                        expression TEXT NOT NULL, action TEXT NOT NULL, outbound TEXT NOT NULL,
                        enabled INTEGER NOT NULL, position INTEGER NOT NULL, extraConditions TEXT NOT NULL
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE managed_rule_sets (
                        id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, label TEXT NOT NULL, type TEXT NOT NULL,
                        source TEXT NOT NULL, format TEXT NOT NULL, interval INTEGER NOT NULL, enabled INTEGER NOT NULL
                    )
                """.trimIndent())
            }
        }

        fun get(context: Context): ProfilesDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, ProfilesDatabase::class.java,
                "nbox-profiles.db").addMigrations(migrateFromV1).build().also { instance = it }
        }
    }
}

internal fun readConfigJson(text: String): Any {
    require('\u0000' !in text) { "Unexpected NUL in JSON" }
    val json = JSONTokener(text)
    val document = json.nextValue()
    require(json.nextClean() == '\u0000') { "Unexpected content after JSON" }
    return document
}

internal fun parseNativeProfile(source: String): NativeProfile {
    require(source.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES)
    val text = source.removePrefix("\uFEFF").trim()
    val document = readConfigJson(text)
    val objectDoc = document as? JSONObject
    if (objectDoc?.has("inbounds") == true) {
        configMode(text)
        return NativeProfile(name = storedLabel(R.string.nx_fff78f172413, "Full sing-box configuration"), document = text, full = true)
    }
    val bundle = when {
        document is JSONArray -> JSONObject().put("outbounds", document)
        objectDoc == null -> error("Only native JSON is accepted by this importer")
        objectDoc.has("outbounds") || objectDoc.has("endpoints") ->
            JSONObject().apply {
                if (objectDoc.has("outbounds")) put("outbounds", objectDoc.getJSONArray("outbounds"))
                if (objectDoc.has("endpoints")) put("endpoints", objectDoc.getJSONArray("endpoints"))
            }
        objectDoc.has("type") -> {
            val protocol = objectDoc.getString("type")
            val key = if (protocol in setOf("wireguard", "tailscale")) "endpoints" else "outbounds"
            // An isolated node with no tag needs an app tag so route-final can refer to it.
            if (objectDoc.optString("tag").isBlank()) objectDoc.put("tag", "imported-node")
            JSONObject().put(key, JSONArray().put(objectDoc))
        }
        else -> error("Missing native outbounds and endpoints")
    }
    val usable = nativeTags(bundle)
    require(usable.isNotEmpty()) { "No usable native node" }
    val label = if (usable.size == 1) usable.first() else storedLabel(R.string.nx_0e660a7eaeb3, "Native node group · ${usable.size}", usable.size)
    return NativeProfile(name = label, document = bundle.toString(), full = false)
}

internal fun NativeProfile.tags(): List<String> = if (full) emptyList() else nativeTags(JSONObject(document))

private fun nativeTags(bundle: JSONObject): List<String> {
    val tags = linkedSetOf<String>()
    val usable = mutableListOf<String>()
    for (key in listOf("outbounds", "endpoints")) {
        val array = bundle.optJSONArray(key) ?: continue
        for (i in 0 until array.length()) {
            val entry = array.getJSONObject(i)
            val tag = entry.getString("tag")
            require(tag.isNotBlank() && tags.add(tag)) { "Native tags must be non-empty and unique" }
            if (entry.getString("type") !in setOf("direct", "block", "dns")) usable.add(tag)
        }
    }
    return usable
}

internal data class ProfileConfig(val json: String, val selector: String = "")

internal inline fun configForProfile(profile: NativeProfile, tag: String, availableProfiles: List<NativeProfile> = emptyList(), generated: () -> String): String =
    buildProfileConfig(profile, tag, availableProfiles, generated = generated).json

/** Extends only app-generated configuration. Full native configurations are never altered. */
internal inline fun buildProfileConfig(profile: NativeProfile, tag: String, availableProfiles: List<NativeProfile>,
    session: String = "", generated: () -> String): ProfileConfig {
    if (profile.full) return ProfileConfig(profile.document)
    val cfg = JSONObject(generated())
    val bundle = runtimeNodes(profile, availableProfiles)
    val outbounds = bundle.optJSONArray("outbounds") ?: JSONArray()
    val endpoints = bundle.optJSONArray("endpoints") ?: JSONArray()
    val active = tag
    val tags = (listOf(outbounds, endpoints)).flatMap { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getString("tag") } }
    check(active in tags)
    // Keep the imported tags untouched. Replace only the app-created direct helper if there
    // is a collision and update only the generated references to it (never imported fields).
    val reserved = generateSequence("nbox-direct") { "${it}_" }.first { it !in tags }
    outbounds.put(JSONObject().put("type", "direct").put("tag", reserved))
    cfg.put("outbounds", outbounds)
    if (endpoints.length() > 0) cfg.put("endpoints", endpoints)
    val group = selectorTag(profile, tags, session)
    if (profile.useSelector) outbounds.put(JSONObject().put("type", "selector").put("tag", group)
        .put("outbounds", JSONArray(profile.tags())).put("default", active)
        .put("interrupt_exist_connections", false))
    val reservations = (tags + reserved + group).toMutableSet()
    val final = chainOutput(if (profile.chainLanding.isNotEmpty()) profile.copy(frontHop = "") else profile, availableProfiles, if (profile.useSelector) group else active, outbounds, endpoints, reservations)
    if (endpoints.length() > 0) cfg.put("endpoints", endpoints)
    val route = cfg.getJSONObject("route")
    route.put("final", final)
    applyRouteChoices(cfg, final, tags.toSet(), reserved,
        outboundCopier(profile, availableProfiles, outbounds, endpoints, reservations))
    if (endpoints.length() > 0) cfg.put("endpoints", endpoints)
    applyRemoteDnsDetour(cfg, reserved)
    // Outbound server names still use route.default_domain_resolver = direct-dns;
    // remote DNS follows the selected outbound without bootstrap recursion.
    return ProfileConfig(cfg.toString(), group.takeIf { profile.useSelector }.orEmpty())
}


internal fun runtimeNodes(profile: NativeProfile, profiles: List<NativeProfile>): JSONObject {
    val doc = JSONObject(profile.document)
    if (profile.chainLanding.isEmpty()) return doc
    val tag = profile.tags().single()
    val outbounds = JSONArray()
    val endpoints = JSONArray()
    val reserved = mutableSetOf(tag)
    val add = outboundCopier(profile, profiles, outbounds, endpoints, reserved, useGroupPolicy = false)
    val front = add(requireNotNull(HopRef.read(profile.frontHop)))
    val landing = requireNotNull(HopRef.read(profile.chainLanding))
    val finish = standaloneLanding(landing, front, profiles, outbounds, endpoints, reserved)
    outbounds.put(JSONObject().put("type", "selector").put("tag", tag).put("outbounds", JSONArray(listOf(finish))))
    return JSONObject().put("outbounds", outbounds).apply { if (endpoints.length() > 0) put("endpoints", endpoints) }
}

internal fun selectorTag(profile: NativeProfile, available: List<String> = profile.allNativeTags(), session: String = ""): String {
    val prefix = "nbox-selector-${profile.id}"
    return generateSequence(if (session.isEmpty()) prefix else "$prefix-$session") { "${it}_" }.first { it !in available }
}


private fun NativeProfile.allNativeTags(): List<String> {
    if (full) return emptyList()
    val json = JSONObject(document)
    return listOf("outbounds", "endpoints").flatMap { key ->
        val values = json.optJSONArray(key) ?: return@flatMap emptyList()
        (0 until values.length()).map { values.getJSONObject(it).getString("tag") }
    }
}
